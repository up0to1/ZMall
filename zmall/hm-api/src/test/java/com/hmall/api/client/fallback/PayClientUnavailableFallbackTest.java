package com.hmall.api.client.fallback;

import com.hmall.api.client.PayClient;
import com.hmall.common.exception.CommonException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PayClientUnavailableFallbackTest {
    @Test void anUnavailablePaymentQueryIsAnExplicitFailureAndNeverAnAbsentPayment() {
        RuntimeException cause = new IllegalStateException("payment query response lost");
        PayClient fallback = new PayClientFallbackFactory().create(cause);
        CommonException error = assertThrows(CommonException.class, () -> fallback.queryPayOrderByBizOrderNo(900L));
        assertEquals(503, error.getCode());
        assertSame(cause, error.getCause());
    }
}
