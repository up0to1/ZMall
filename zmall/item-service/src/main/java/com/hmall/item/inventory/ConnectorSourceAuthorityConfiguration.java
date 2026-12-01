package com.hmall.item.inventory;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

@Configuration
@EnableConfigurationProperties(ConnectorSourceAuthorityProperties.class)
public class ConnectorSourceAuthorityConfiguration {
    @Bean
    @LoadBalanced
    public RestTemplate connectorSourceAuthorityRestTemplate(
            RestTemplateBuilder builder, ConnectorSourceAuthorityProperties properties) {
        int timeout = Math.max(1, properties.getTimeoutMillis());
        return builder.setConnectTimeout(Duration.ofMillis(timeout))
                .setReadTimeout(Duration.ofMillis(timeout))
                .build();
    }
}
