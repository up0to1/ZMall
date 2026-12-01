package com.hmall.trade.controller;

import com.hmall.common.exception.BadRequestException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountErasureControllerTest {
    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final AccountErasureController controller = new AccountErasureController(jdbcTemplate);

    @Test
    void completedOrderFactsRemainAnonymousAndRetryRecordsAreRemoved() {
        long userId = 42L;
        when(jdbcTemplate.queryForObject(contains("status IN (1,2,3,7)"), eq(Integer.class), eq(userId)))
                .thenReturn(0);

        controller.erase(userId);

        verify(jdbcTemplate).update(contains("UPDATE order_logistics"), eq(userId));
        verify(jdbcTemplate).update(eq("DELETE FROM user_coupon WHERE user_id=?"), eq(userId));
        verify(jdbcTemplate).update(eq("DELETE FROM checkout_request WHERE user_id=?"), eq(userId));
        verify(jdbcTemplate).update(eq("DELETE FROM checkout_attempt_fence WHERE user_id=?"), eq(userId));
        verify(jdbcTemplate).update(eq("UPDATE `order` SET user_id=? WHERE user_id=?"), eq(0L), eq(userId));
    }

    @Test
    void inFlightOrdersPreventAnyErasureMutation() {
        long userId = 42L;
        when(jdbcTemplate.queryForObject(contains("status IN (1,2,3,7)"), eq(Integer.class), eq(userId)))
                .thenReturn(1);

        assertThrows(BadRequestException.class, () -> controller.erase(userId));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }
}
