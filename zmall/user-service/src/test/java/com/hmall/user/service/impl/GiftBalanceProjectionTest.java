package com.hmall.user.service.impl;

import com.hmall.common.config.RedisConstants;
import com.hmall.user.domain.po.AiCreditsAccount;
import com.hmall.user.mapper.AiCreditsAccountMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GiftBalanceProjectionTest {
    @Test
    void projectionTracksConsumptionRollbackAndExpiryUsingRemainingBatches() {
        AiCreditsAccountMapper accounts = mock(AiCreditsAccountMapper.class);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        HashOperations<String, Object, Object> hashes = mock(HashOperations.class);
        when(redis.opsForHash()).thenReturn(hashes);
        AiCreditsAccount account = new AiCreditsAccount().setId(1L).setFreeCredits(50);
        when(accounts.selectOne(any())).thenReturn(account);
        doAnswer(call -> {
            AiCreditsAccount update = call.getArgument(0);
            account.setFreeCredits(update.getFreeCredits());
            return 1;
        }).when(accounts).updateById(any());
        long now = LocalDateTime.now().toEpochSecond(ZoneOffset.UTC);
        String expires = String.valueOf(now + 60);
        String key = RedisConstants.AI_CREDITS_FREE_KEY + 1;
        when(hashes.entries(key)).thenReturn(Map.of(expires, "30"), Map.of(expires, "50"), Map.of("1", "50"));
        GiftBalanceProjection projection = new GiftBalanceProjection(redis, accounts);
        for (int expected : new int[] {30, 50, 0}) {
            assertEquals(expected, projection.refresh(1L).getFreeBalance().intValue());
            assertEquals(expected, account.getFreeCredits().intValue());
        }
        verify(hashes).delete(key, "1");
    }
}
