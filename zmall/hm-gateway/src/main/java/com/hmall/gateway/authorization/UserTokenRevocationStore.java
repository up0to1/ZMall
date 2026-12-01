package com.hmall.gateway.authorization;

import com.hmall.common.config.AuthTokenConstants;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

@Component
@RequiredArgsConstructor
public class UserTokenRevocationStore {
    private final ReactiveStringRedisTemplate redisTemplate;

    public Mono<Boolean> isRevoked(Long userId) {
        return redisTemplate.opsForValue()
                .get(AuthTokenConstants.REVOKED_USER_PREFIX + userId)
                .map(ignored -> true)
                .defaultIfEmpty(false);
    }
}
