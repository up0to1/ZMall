package com.hmall.pay.controller;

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
    void settledPaymentFactsAreRetainedWithAccountAndProviderDetailsRemoved() {
        long userId = 42L;
        when(jdbcTemplate.queryForObject(contains("status IN (0,1,4,5)"), eq(Integer.class), eq(userId)))
                .thenReturn(0);

        controller.erase(userId);

        verify(jdbcTemplate).update(contains("UPDATE pay_order SET biz_user_id=?"),
                eq(0L), eq(0L), eq(0L), eq(userId));
    }

    @Test
    void pendingOrUnknownPaymentPreventsAnyAnonymization() {
        long userId = 42L;
        when(jdbcTemplate.queryForObject(contains("status IN (0,1,4,5)"), eq(Integer.class), eq(userId)))
                .thenReturn(1);

        assertThrows(BadRequestException.class, () -> controller.erase(userId));

        verify(jdbcTemplate, never()).update(anyString(), any(Object[].class));
    }
}
