package com.hmall.user.authority;

import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.FileSystemResource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class MallworkAuthMysqlTest {
    private JdbcTemplate jdbc;
    private MallworkAuthService service;
    private SourceAuthProperties properties;
    private final AtomicReference<Instant> time = new AtomicReference<>(Instant.parse("2026-11-10T00:00:00Z"));
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    @BeforeEach void setup() {
        String url = System.getenv("ZMALL_AUTH_FIXTURE_JDBC");
        Assumptions.assumeTrue(url != null && url.contains("/mallwork_auth_fixture?"), "isolated fixture required");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "root", "isolated-fixture-only");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE IF NOT EXISTS `user` (id BIGINT PRIMARY KEY,username VARCHAR(128) UNIQUE,password VARCHAR(100),status INT,role INT,authority_version BIGINT)");
        jdbc.execute("CREATE DATABASE IF NOT EXISTS `hm-social`");
        jdbc.execute("CREATE TABLE IF NOT EXISTS `hm-social`.shop (id BIGINT PRIMARY KEY,user_id BIGINT,shop_name VARCHAR(128))");
        try {
            String sql = java.nio.file.Files.readString(java.nio.file.Path.of("/workspace/db/migrations/022_mallwork_delegated_auth.sql"));
            for (String statement : sql.substring(0,sql.indexOf("DELIMITER $$")).split(";")) if (!statement.isBlank()) jdbc.execute(statement);
            String trigger = sql.substring(sql.indexOf("CREATE TRIGGER"),sql.indexOf("END$$") + 3);
            jdbc.execute(trigger);
            String after = sql.substring(sql.indexOf("DELIMITER ;") + "DELIMITER ;".length());
            for (String statement : after.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        } catch (java.io.IOException failure) { throw new IllegalStateException("fixture migration unavailable",failure); }
        jdbc.update("DELETE FROM mallwork_auth_used_refresh"); jdbc.update("DELETE FROM mallwork_auth_session");
        jdbc.update("DELETE FROM `user`"); jdbc.update("DELETE FROM `hm-social`.shop");
        for (int role = 1; role <= 3; role++) jdbc.update("INSERT INTO `user` VALUES (?,?,?,?,?,?)", role, "fixture" + role, encoder.encode("fixture-password"), 1, role, role == 2 ? 7 : 1);
        jdbc.update("INSERT INTO `user` VALUES (4,'fixture4',?,1,1,1)",encoder.encode("fixture-password"));
        jdbc.update("INSERT INTO `hm-social`.shop VALUES (2,2,'Owned shop'),(9,9,'Other shop'),(8,2,'Non-native owner identity')");
        properties = new SourceAuthProperties(); properties.setMallworkClientIds(Set.of("mallwork", "other"));
        Clock clock = new Clock() {
            public ZoneId getZone() { return ZoneOffset.UTC; }
            public Clock withZone(ZoneId zone) { return this; }
            public Instant instant() { return time.get(); }
        };
        ProxyFactory factory = new ProxyFactory(new MallworkAuthService(jdbc,encoder,properties,clock));
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(dataSource),new AnnotationTransactionAttributeSource()));
        service = (MallworkAuthService) factory.getProxy();
    }
    private Map<String,Object> login(int role) { return service.login("mallwork","fixture" + role,"fixture-password",true,"fixture device"); }
    private String field(Map<String,Object> result,String field) { return result.get(field).toString(); }
    private Map<String,Object> verify(Map<String,Object> result) { return service.verify("mallwork",field(result,"session_id"),field(result,"access_token")); }
    private Map<String,Object> refresh(Map<String,Object> result) { return service.refresh("mallwork",field(result,"session_id"),field(result,"refresh_token")); }

    @Test void nativeStoreOwnershipAndNoTokensInVerify() {
        assertTrue(((List<?>)login(1).get("stores")).isEmpty());
        Map<String,Object> merchant = login(2);
        assertEquals(List.of(Map.of("id","2","name","Owned shop"),Map.of("id","8","name","Non-native owner identity")),merchant.get("stores"));
        Map<String,Object> principal = verify(merchant);
        assertEquals(7L, ((Number)((Map<?,?>)principal.get("user")).get("authority_version")).longValue());
        assertEquals(7L, ((Number)((Map<?,?>)refresh(merchant).get("user")).get("authority_version")).longValue());
        assertEquals(Set.of("session_id","source_instance_id","access_expires_at","refresh_expires_at","user","stores"),principal.keySet());
        assertTrue(((List<?>)login(3).get("stores")).isEmpty());
        String stored = jdbc.queryForMap("SELECT * FROM mallwork_auth_session WHERE session_id=?",merchant.get("session_id")).toString();
        assertFalse(stored.contains(field(merchant,"access_token"))); assertFalse(stored.contains(field(merchant,"refresh_token")));
    }
    @Test void rotationInvalidatesOldAccessAndReplayCommitsRevocation() {
        Map<String,Object> first = login(1); Map<String,Object> next = refresh(first);
        assertEquals(first.get("refresh_expires_at"),next.get("refresh_expires_at"));
        assertNotEquals(first.get("refresh_token"),next.get("refresh_token"));
        assertThrows(MallworkAuthService.Denied.class,() -> verify(first)); verify(next);
        assertThrows(MallworkAuthService.Denied.class,() -> refresh(first));
        assertEquals(1,jdbc.queryForObject("SELECT revoked FROM mallwork_auth_session WHERE session_id=?",Integer.class,first.get("session_id")));
        assertThrows(MallworkAuthService.Denied.class,() -> verify(next));
    }
    @Test void unknownTokensWrongClientAndWrongSourceDoNotRevoke() {
        Map<String,Object> first = login(1);
        assertThrows(MallworkAuthService.Denied.class,() -> service.refresh("mallwork",field(first,"session_id"),"unknown"));
        assertThrows(MallworkAuthService.Denied.class,() -> service.revoke("other",field(first,"session_id"),field(first,"access_token")));
        assertThrows(MallworkAuthService.Denied.class,() -> service.refresh("other",field(first,"session_id"),field(first,"refresh_token")));
        properties.setInstanceId("other-instance"); assertThrows(MallworkAuthService.Denied.class,() -> verify(first));
        properties.setInstanceId("zmall-primary"); verify(first);
    }
    @Test void accountStatusRolePasswordAndVersionChangesInvalidate() {
        for (String mutation : List.of("status=0","role=3","password='changed'","authority_version=authority_version+1")) {
            Map<String,Object> first = login(1);
            jdbc.update("UPDATE `user` SET " + mutation + " WHERE id=1");
            assertThrows(MallworkAuthService.Denied.class,() -> verify(first));
            assertThrows(MallworkAuthService.Denied.class,() -> refresh(first));
            jdbc.update("UPDATE `user` SET status=1,role=1,password=?,authority_version=1 WHERE id=1",encoder.encode("fixture-password"));
            assertThrows(MallworkAuthService.Denied.class,() -> verify(first));
        }
    }
    @Test void refreshAlsoChecksCurrentAccountAndRevocationIsDeviceLocal() {
        Map<String,Object> first = login(1); Map<String,Object> second = login(1);
        service.revoke("mallwork",field(first,"session_id"),field(first,"access_token"));
        assertThrows(MallworkAuthService.Denied.class,() -> refresh(first)); verify(second);
        jdbc.update("UPDATE `user` SET status=0 WHERE id=1");
        assertThrows(MallworkAuthService.Denied.class,() -> refresh(second));
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM mallwork_auth_session WHERE revoked=1",Integer.class));
    }
    @Test void absoluteCapAndAccessExpiration() {
        Map<String,Object> first = login(1);
        time.set(time.get().plusSeconds(300)); assertThrows(MallworkAuthService.Denied.class,() -> verify(first));
        Map<String,Object> next = refresh(first);
        time.set(Instant.ofEpochSecond(((Number)first.get("refresh_expires_at")).longValue()).minusSeconds(10));
        Map<String,Object> last = refresh(next);
        assertEquals(last.get("access_expires_at"),last.get("refresh_expires_at"));
        time.set(time.get().plusSeconds(10)); assertThrows(MallworkAuthService.Denied.class,() -> refresh(last));
    }
    @Test void idleSessionCannotResumeAfterFreezeUnfreezeOrRolePasswordRoundTrip() {
        for (String[] mutations : List.of(new String[]{"status=0","status=1"},new String[]{"role=3","role=1"},new String[]{"password='temporary'","password=password"})) {
            Map<String,Object> first = login(1);
            String original = jdbc.queryForObject("SELECT password FROM `user` WHERE id=1",String.class);
            jdbc.update("UPDATE `user` SET " + mutations[0] + " WHERE id=1");
            if (mutations[0].startsWith("password")) jdbc.update("UPDATE `user` SET password=? WHERE id=1",original);
            else jdbc.update("UPDATE `user` SET " + mutations[1] + " WHERE id=1");
            assertThrows(MallworkAuthService.Denied.class,() -> verify(first));
            assertThrows(MallworkAuthService.Denied.class,() -> refresh(first));
        }
    }
    @Test void concurrentRefreshSerializesAndTrustedReplayRevokesFamily() throws Exception {
        Map<String,Object> first = login(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Callable<Boolean> refresh = () -> { try { refresh(first); return true; } catch (MallworkAuthService.Denied denied) { return false; } };
            Future<Boolean> one = executor.submit(refresh); Future<Boolean> two = executor.submit(refresh);
            assertNotEquals(one.get(20,TimeUnit.SECONDS),two.get(20,TimeUnit.SECONDS));
            assertEquals(1,jdbc.queryForObject("SELECT revoked FROM mallwork_auth_session WHERE session_id=?",Integer.class,first.get("session_id")));
        } finally { executor.shutdownNow(); }
    }
}
