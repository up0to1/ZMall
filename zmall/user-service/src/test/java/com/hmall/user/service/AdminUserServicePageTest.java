package com.hmall.user.service;

import com.hmall.api.client.CartClient;
import com.hmall.api.client.AiOutfitClient;
import com.hmall.api.client.ItemClient;
import com.hmall.api.client.PayClient;
import com.hmall.api.client.SocialClient;
import com.hmall.api.client.TradeClient;
import com.hmall.user.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.exception.CommonException;
import com.hmall.user.domain.po.User;
import com.hmall.common.enums.UserRole;
import com.hmall.common.config.JwtProperties;
import com.hmall.common.service.FileStorageStrategy;
import com.hmall.user.enums.UserStatus;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.RowMapper;

import java.time.Duration;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminUserServicePageTest {
    private final UserMapper userMapper = mock(UserMapper.class);
    private final AdminUserService service = new AdminUserService(
            userMapper, mock(PasswordEncoder.class), mock(JdbcTemplate.class), mock(StringRedisTemplate.class),
            mock(JwtProperties.class), mock(FileStorageStrategy.class), mock(CartClient.class),
            mock(TradeClient.class), mock(PayClient.class), mock(SocialClient.class), mock(ItemClient.class),
            mock(AiOutfitClient.class));

    @Test
    void permanentErasureCannotDeleteTheReservedAnonymousAnchor() {
        assertThrows(ForbiddenException.class, () -> service.erase(123L, 0L));
        verifyNoInteractions(userMapper);
    }

    @Test
    void permanentErasureRetainsAnonymizedFinancialFactsAndRemovesAccountData() {
        long userId = 42L;
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        var jdbc = mock(JdbcTemplate.class);
        var mapper = mock(UserMapper.class);
        var trade = mock(TradeClient.class);
        var pay = mock(PayClient.class);
        var social = mock(SocialClient.class);
        var item = mock(ItemClient.class);
        var cart = mock(CartClient.class);
        var aiOutfit = mock(AiOutfitClient.class);
        var jwt = new JwtProperties();
        jwt.setTokenTTL(Duration.ofHours(1));
        var sut = new AdminUserService(mapper, mock(PasswordEncoder.class), jdbc, redis, jwt,
                mock(FileStorageStrategy.class), cart, trade, pay, social, item, aiOutfit);
        when(redis.opsForValue()).thenReturn(values);
        when(redis.keys(anyString())).thenReturn(Collections.emptySet());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(userId))).thenReturn(0);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<List<String>>>any(), eq(userId)))
                .thenReturn(Collections.emptyList());
        when(mapper.selectAdminTargetForUpdate(userId)).thenReturn(new User().setId(userId)
                .setStatus(UserStatus.FROZEN).setRole(UserRole.CONSUMER).setBalance(0));
        when(mapper.deleteById(userId)).thenReturn(1);

        sut.erase(99L, userId);

        verify(trade).checkUserOrderErasure(userId);
        verify(pay).checkUserPaymentErasure(userId);
        verify(trade).eraseUserOrderData(userId);
        verify(pay).eraseUserPaymentData(userId);
        verify(aiOutfit).eraseUserMemory(userId, userId);
        verify(jdbc).update(eq("UPDATE ai_credits_recharge SET user_id = ? WHERE user_id = ?"), eq(0L), eq(userId));
        verify(jdbc).update(contains("UPDATE user_balance_ledger SET user_id = CASE"),
                eq(userId), eq(0L), eq(userId), eq(0L), eq(userId), eq(userId));
        verify(jdbc).update(eq("DELETE FROM address WHERE user_id = ?"), eq(userId));
        verify(jdbc).update(eq("DELETE FROM user_body_profile WHERE user_id = ?"), eq(userId));
        verify(jdbc).update(eq("DELETE FROM user_preference WHERE user_id = ?"), eq(userId));
        verify(mapper).deleteById(userId);
        verify(jdbc, never()).update(contains("DELETE FROM `order`"), any(Object[].class));
        verify(jdbc, never()).update(contains("DELETE FROM pay_order"), any(Object[].class));
    }

    @Test
    void permanentErasureFailsClosedWhenAiMemoryStoreIsUnavailable() {
        long userId = 43L;
        var redis = mock(StringRedisTemplate.class);
        var values = mock(ValueOperations.class);
        var jdbc = mock(JdbcTemplate.class);
        var mapper = mock(UserMapper.class);
        var aiOutfit = mock(AiOutfitClient.class);
        var jwt = new JwtProperties();
        jwt.setTokenTTL(Duration.ofHours(1));
        var sut = new AdminUserService(mapper, mock(PasswordEncoder.class), jdbc, redis, jwt,
                mock(FileStorageStrategy.class), mock(CartClient.class), mock(TradeClient.class),
                mock(PayClient.class), mock(SocialClient.class), mock(ItemClient.class), aiOutfit);
        when(redis.opsForValue()).thenReturn(values);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(userId))).thenReturn(0);
        when(mapper.selectAdminTargetForUpdate(userId)).thenReturn(new User().setId(userId)
                .setStatus(UserStatus.FROZEN).setRole(UserRole.CONSUMER).setBalance(0));
        org.mockito.Mockito.doThrow(new IllegalStateException("ai-outfit unavailable"))
                .when(aiOutfit).eraseUserMemory(userId, userId);

        CommonException failure = assertThrows(CommonException.class, () -> sut.erase(99L, userId));

        assertEquals(503, failure.getCode());
        verify(mapper, never()).deleteById(userId);
    }
}
