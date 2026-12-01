package com.hmall.gateway.authorization;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;

@Component
public class CurrentAccountRoleClient {
    private final WebClient web;

    public CurrentAccountRoleClient(WebClient.Builder loadBalancedWebClientBuilder) {
        web = loadBalancedWebClientBuilder.baseUrl("http://user-service").build();
    }

    public Mono<Boolean> matches(Long userId, Integer signedRole) {
        return web.get().uri("/users/internal/governance/{id}", userId).retrieve()
                .bodyToMono(Integer.class).map(role -> role.equals(signedRole)).defaultIfEmpty(false)
                .timeout(Duration.ofSeconds(2));
    }
}
