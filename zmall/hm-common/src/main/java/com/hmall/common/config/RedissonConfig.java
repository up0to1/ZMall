package com.hmall.common.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConditionalOnClass(name = "org.redisson.api.RedissonClient")
public class RedissonConfig {

    @Value("${spring.redis.host:${spring.data.redis.host:localhost}}")
    private String redisHost;

    @Value("${spring.redis.port:${spring.data.redis.port:6379}}")
    private int redisPort;

    @Value("${spring.redis.username:${spring.data.redis.username:}}")
    private String redisUsername;

    @Value("${spring.redis.password:${spring.data.redis.password:}}")
    private String redisPassword;

    @Value("${spring.redis.database:${spring.data.redis.database:0}}")
    private int redisDatabase;

    @Bean
    public RedissonClient redissonClient() {
        return Redisson.create(connectionConfig());
    }

    Config connectionConfig() {
        Config config = new Config();
        org.redisson.config.SingleServerConfig server = config.useSingleServer()
                .setAddress("redis://" + redisHost + ":" + redisPort).setDatabase(redisDatabase);
        if (!redisUsername.isEmpty()) server.setUsername(redisUsername);
        if (!redisPassword.isEmpty()) server.setPassword(redisPassword);
        return config;
    }
}