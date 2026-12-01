package com.hmall.user.authority;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.user.controller.MallworkAuthController;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import javax.sql.DataSource;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.util.Set;
import java.util.Map;

@EnabledIfEnvironmentVariable(named="ZMALL_AUTH_FIXTURE_SERVER", matches="true")
class MallworkAuthFixtureServerTest {
    @Configuration @EnableWebMvc @EnableTransactionManagement
    static class FixtureConfig {
        @Bean java.util.concurrent.atomic.AtomicLong clockOffset() { return new java.util.concurrent.atomic.AtomicLong(); }
        @Bean DataSource dataSource() {
            String url = System.getenv("ZMALL_AUTH_FIXTURE_JDBC");
            if (url == null || !url.contains("/mallwork_auth_fixture?")) throw new IllegalStateException("isolated fixture database required");
            return new DriverManagerDataSource(url,"root","isolated-fixture-only");
        }
        @Bean JdbcTemplate jdbc(DataSource dataSource) { return new JdbcTemplate(dataSource); }
        @Bean PlatformTransactionManager transactionManager(DataSource dataSource) { return new DataSourceTransactionManager(dataSource); }
        @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }
        @Bean SourceAuthProperties properties() {
            SourceAuthProperties properties = new SourceAuthProperties();
            String secret = System.getenv("ZMALL_AUTH_FIXTURE_SECRET");
            if (secret == null || secret.length() < 32) throw new IllegalStateException("fixture secret required");
            properties.setClientSecrets(Map.of("mallwork",secret)); properties.setMallworkClientIds(Set.of("mallwork"));
            return properties;
        }
        @Bean SourceAuthAuthenticator authenticator(SourceAuthProperties properties,JdbcTemplate jdbc) {
            jdbc.execute("CREATE TABLE IF NOT EXISTS source_auth_nonce (client_id VARCHAR(64),nonce VARCHAR(128),expires_at DATETIME(6),PRIMARY KEY(client_id,nonce))");
            return new SourceAuthAuthenticator(properties,(client,nonce,expires) -> {
                try { jdbc.update("INSERT INTO source_auth_nonce VALUES (?,?,?)",client,nonce,Timestamp.from(expires)); return true; }
                catch (org.springframework.dao.DuplicateKeyException replay) { return false; }
            });
        }
        @Bean MallworkAuthService service(JdbcTemplate jdbc,PasswordEncoder encoder,SourceAuthProperties properties,java.util.concurrent.atomic.AtomicLong offset) {
            java.time.Clock clock = new java.time.Clock() {
                public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
                public java.time.Clock withZone(java.time.ZoneId zone) { return this; }
                public java.time.Instant instant() { return java.time.Instant.now().plusSeconds(offset.get()); }
            };
            return new MallworkAuthService(jdbc,encoder,properties,clock);
        }
        @Bean FixtureControl fixtureControl(JdbcTemplate jdbc,PasswordEncoder encoder,java.util.concurrent.atomic.AtomicLong offset) { return new FixtureControl(jdbc,encoder,offset); }
        @Bean ObjectMapper mapper() { return new ObjectMapper(); }
        @Bean MallworkAuthController controller(SourceAuthAuthenticator auth,MallworkAuthService service,ObjectMapper mapper) { return new MallworkAuthController(auth,service,mapper); }
    }
    @org.springframework.web.bind.annotation.RestController
    static class FixtureControl {
        private final JdbcTemplate jdbc;
        private final PasswordEncoder encoder;
        private final java.util.concurrent.atomic.AtomicLong offset;
        FixtureControl(JdbcTemplate jdbc,PasswordEncoder encoder,java.util.concurrent.atomic.AtomicLong offset) { this.jdbc=jdbc; this.encoder=encoder; this.offset=offset; }
        @org.springframework.web.bind.annotation.PostMapping("/__fixture/account")
        Map<String,Object> account(@org.springframework.web.bind.annotation.RequestHeader("X-Fixture-Control-Secret") String secret,@org.springframework.web.bind.annotation.RequestBody com.fasterxml.jackson.databind.JsonNode body) {
            authorize(secret);
            int id=body.path("id").asInt();
            if(id<1 || id>4) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);
            if(body.has("status")) jdbc.update("UPDATE `user` SET status=? WHERE id=?",body.get("status").asInt(),id);
            if(body.has("role")) jdbc.update("UPDATE `user` SET role=? WHERE id=?",body.get("role").asInt(),id);
            if(body.has("password")) jdbc.update("UPDATE `user` SET password=? WHERE id=?",encoder.encode(body.get("password").asText()),id);
            if(body.path("increment_authority").asBoolean()) jdbc.update("UPDATE `user` SET authority_version=authority_version+1 WHERE id=?",id);
            return Map.of("updated",true);
        }
        @org.springframework.web.bind.annotation.PostMapping("/__fixture/clock")
        Map<String,Object> clock(@org.springframework.web.bind.annotation.RequestHeader("X-Fixture-Control-Secret") String secret,@org.springframework.web.bind.annotation.RequestBody com.fasterxml.jackson.databind.JsonNode body) {
            authorize(secret); long seconds=body.path("offset_seconds").asLong();
            if(seconds<0 || seconds>691200) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);
            offset.set(seconds); return Map.of("updated",true);
        }
        private void authorize(String secret) {
            if(!java.security.MessageDigest.isEqual(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8),System.getenv("ZMALL_AUTH_FIXTURE_SECRET").getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.UNAUTHORIZED);
        }
    }
    @Test void serveActualControllerAndTransactionalServiceWithoutProductionDependencies() throws Exception {
        new MallworkAuthMysqlTest().setup();
        Tomcat tomcat = new Tomcat(); tomcat.setPort(8083); tomcat.getConnector();
        String base = Files.createTempDirectory("mallwork-auth-fixture-").toString(); tomcat.setBaseDir(base);
        Context context = tomcat.addContext("",base);
        AnnotationConfigWebApplicationContext spring = new AnnotationConfigWebApplicationContext(); spring.register(FixtureConfig.class);
        Tomcat.addServlet(context,"auth",new DispatcherServlet(spring)).setLoadOnStartup(1);
        context.addServletMappingDecoded("/","auth");
        tomcat.start();
        try { Thread.sleep(3600000); } finally { tomcat.stop(); tomcat.destroy(); spring.close(); }
    }
}
