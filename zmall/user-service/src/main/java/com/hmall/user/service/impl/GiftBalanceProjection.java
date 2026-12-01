package com.hmall.user.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hmall.api.dto.CreditsBalanceDTO;
import com.hmall.common.config.RedisConstants;
import com.hmall.user.domain.po.AiCreditsAccount;
import com.hmall.user.mapper.AiCreditsAccountMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

@Service
@RequiredArgsConstructor
public class GiftBalanceProjection {
    private static final long EXPIRING_SOON_THRESHOLD_SECONDS = 3 * 24 * 3600L;
    private final StringRedisTemplate stringRedisTemplate;
    private final AiCreditsAccountMapper accountMapper;

    /** Lock before reading Redis so an older snapshot cannot overwrite a newer one. */
    @Transactional
    public CreditsBalanceDTO refresh(Long userId) {
        AiCreditsAccount account = accountMapper.selectOne(new LambdaQueryWrapper<AiCreditsAccount>()
                .eq(AiCreditsAccount::getUserId, userId).last("FOR UPDATE"));
        String freeHashKey = RedisConstants.AI_CREDITS_FREE_KEY + userId;
        long currentTime = LocalDateTime.now().toEpochSecond(ZoneOffset.UTC);
        long expiringSoonThreshold = currentTime + EXPIRING_SOON_THRESHOLD_SECONDS;

        // 扫描 free Hash，清理过期项 + 求和 + 找最近过期
        var entries = stringRedisTemplate.opsForHash().entries(freeHashKey);
        int totalFree = 0;
        int expiringSoon = 0;
        long nearestExpiryTs = Long.MAX_VALUE;
        List<String> expiredFields = new ArrayList<>();

        for (var entry : entries.entrySet()) {
            String expireTsStr = (String) entry.getKey();
            int count = Integer.parseInt((String) entry.getValue());
            long expireTs = Long.parseLong(expireTsStr);
            if (expireTs <= currentTime) {
                expiredFields.add(expireTsStr);
            } else {
                totalFree += count;
                if (expireTs < expiringSoonThreshold) {
                    expiringSoon += count;
                }
                if (expireTs < nearestExpiryTs) {
                    nearestExpiryTs = expireTs;
                }
            }
        }

        // 清理过期项
        if (!expiredFields.isEmpty()) {
            stringRedisTemplate.opsForHash().delete(freeHashKey, expiredFields.toArray());
        }
        if (account != null && !Integer.valueOf(totalFree).equals(account.getFreeCredits())) {
            accountMapper.updateById(new AiCreditsAccount().setId(account.getId()).setFreeCredits(totalFree));
        }
        CreditsBalanceDTO dto = new CreditsBalanceDTO();
        dto.setUserId(userId);
        dto.setFreeBalance(totalFree);
        dto.setExpiringSoon(expiringSoon);
        dto.setFirstGiftReceived(account != null && Integer.valueOf(1).equals(account.getFirstGiftReceived()));
        if (nearestExpiryTs != Long.MAX_VALUE) {
            dto.setNearestExpiry(LocalDateTime.ofEpochSecond(nearestExpiryTs, 0, ZoneOffset.UTC));
        }
        return dto;
    }
}
