package com.hmall.common.config;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.redisson.config.Config;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class RedisConnectionSettingsTest {
    @Test
    void bootPropertiesPreserveAuthenticationAndDatabaseInBothClients() {
        Map<String, Object> values = new HashMap<>();
        values.put("spring.redis.host", "redis");
        values.put("spring.redis.port", "6380");
        values.put("spring.redis.username", "test-user");
        values.put("spring.redis.password", "test-only-password");
        values.put("spring.redis.database", "4");
        // Canonical Boot 2.7 settings win when a legacy Nacos config also exists.
        values.put("spring.data.redis.host", "obsolete-redis");
        values.put("spring.data.redis.port", "6379");
        values.put("spring.data.redis.password", "obsolete-test-only");
        values.put("spring.data.redis.database", "0");
        check(values, "redis", 6380, "test-user", "test-only-password", 4);
    }

    @Test
    void legacyPropertiesRemainSupported() {
        Map<String, Object> values = new HashMap<>();
        values.put("spring.data.redis.host", "legacy-redis");
        values.put("spring.data.redis.port", "6379");
        values.put("spring.data.redis.password", "legacy-test-only");
        values.put("spring.data.redis.database", "2");
        check(values, "legacy-redis", 6379, null, "legacy-test-only", 2);
    }

    private void check(Map<String, Object> values, String host, int port, String user, String password, int db) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", values));
            context.register(RedisConfig.class);
            // Redisson config is created without opening a network connection.

            context.refresh();
            LettuceConnectionFactory factory = context.getBean(LettuceConnectionFactory.class);
            assertEquals(host, factory.getHostName());
            assertEquals(port, factory.getPort());
            assertEquals(db, factory.getDatabase());
            assertEquals(user, factory.getStandaloneConfiguration().getUsername());
            assertEquals(password, new String(factory.getStandaloneConfiguration().getPassword().get()));
            RedissonConfig settings = new RedissonConfig();
            context.getAutowireCapableBeanFactory().autowireBean(settings);
            Config redisson = settings.connectionConfig();
            assertEquals("redis://" + host + ":" + port, redisson.useSingleServer().getAddress());
            assertEquals(db, redisson.useSingleServer().getDatabase());
            assertEquals(user, redisson.useSingleServer().getUsername());
            assertEquals(password, redisson.useSingleServer().getPassword());
        }
    }
}
