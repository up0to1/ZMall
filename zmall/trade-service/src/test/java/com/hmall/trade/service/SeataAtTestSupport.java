package com.hmall.trade.service;

import io.seata.rm.RMClient;
import io.seata.tm.TMClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.net.*;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

/** Standalone Seata bootstrapping, no business SpringBootTest or remote discovery. */
final class SeataAtTestSupport {
    static JdbcTemplate initialize(boolean online) throws Exception {
        ((ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)).setLevel(ch.qos.logback.classic.Level.WARN);
        assertNotNull(System.getenv("ZMALL_TEST_MYSQL_URL"));
        assertTrue(System.getenv("ZMALL_TEST_MYSQL_URL").matches("jdbc:mysql://127\\.0\\.0\\.1:33077/\\??.*"));
        try(Socket socket=new Socket()) {
            if(online) socket.connect(new InetSocketAddress("127.0.0.1",18091),2000);
            else assertThrows(java.io.IOException.class,()->socket.connect(new InetSocketAddress("127.0.0.1",18091),2000),"Offline gate requires the dedicated test TC to be stopped");
        }
        Path root=Path.of("").toAbsolutePath();
        while(root!=null && !Files.isDirectory(root.resolve("db/migrations"))) root=root.getParent();
        assertNotNull(root);
        Path fixtures=root.resolve("tests/fixtures/seata");
        System.setProperty("seata.config.name","file:"+fixtures.resolve("tc-registry.conf").toString().replace('\\','/'));
        var environment=new org.springframework.core.env.StandardEnvironment();
        environment.getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("isolated-at",java.util.Map.of(
                "seata.config.type","file","seata.config.file.name","file:"+fixtures.resolve("tc-file.conf").toString().replace('\\','/'),
                "seata.registry.type","file","seata.service.vgroupMapping.mallwork_inventory_test","default",
                "seata.service.grouplist.default","127.0.0.1:18091")));
        io.seata.spring.boot.autoconfigure.SeataCoreEnvironmentPostProcessor.init();
        new io.seata.spring.boot.autoconfigure.SeataClientEnvironmentPostProcessor()
                .postProcessEnvironment(environment,new org.springframework.boot.SpringApplication());
        var tc=new JdbcTemplate(new DriverManagerDataSource("jdbc:mysql://127.0.0.1:33077/zmall_test_tc_journal_20261014?useSSL=false&allowPublicKeyRetrieval=true",
                "root",System.getenv("ZMALL_TEST_MYSQL_PASSWORD")));
        assertEquals(0,tc.queryForObject("SELECT COUNT(*) FROM global_table",Integer.class));
        TMClient.init("mallwork-at-test","mallwork_inventory_test");
        if(online) RMClient.init("mallwork-at-test","mallwork_inventory_test");
        return tc;
    }
}
