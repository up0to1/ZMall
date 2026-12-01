package com.hmall.trade.service;

import com.hmall.common.exception.CommonException;
import com.hmall.common.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AutomaticTimeoutPaymentReconciliationTest {
    @AfterEach void clearUser() { UserContext.removeUser(); }
    static Stream<Arguments> entryOutcomes() {
        return Stream.of("scheduled-item", "scheduled-coupon", "scheduled-seckill", "list-sku", "list-legacy")
                .flatMap(entry -> Stream.of("processing", "unknown", "unavailable", "closed", "paid")
                        .map(outcome -> Arguments.of(entry, outcome)));
    }

    // Each real automatic entry used to bypass payment lookup and cancel the pending business order.
    @ParameterizedTest(name = "{0} checks {1} before any terminal order transition")
    @MethodSource("entryOutcomes")
    void everyAutomaticTimeoutEntryReconcilesPaymentBeforeCancelling(String entry, String outcome) {
        AutomaticTimeoutFixture fixture = new AutomaticTimeoutFixture();
        if (entry.startsWith("list")) UserContext.setUser(41L);
        switch (outcome) {
            case "processing": when(fixture.payments.closeForOrderTimeout(900L, 41L, 1200)).thenReturn(4); break;
            case "unknown": when(fixture.payments.closeForOrderTimeout(900L, 41L, 1200)).thenReturn(5); break;
            case "unavailable": when(fixture.payments.closeForOrderTimeout(900L, 41L, 1200)).thenThrow(new CommonException("payment unavailable", 503)); break;
            case "closed": when(fixture.payments.closeForOrderTimeout(900L, 41L, 1200)).thenReturn(2); break;
            case "paid": when(fixture.payments.closeForOrderTimeout(900L, 41L, 1200)).thenReturn(3); break;
            default: fail(outcome);
        }
        assertDoesNotThrow(() -> fixture.enter(entry));
        int wantState = outcome.equals("closed") ? 5 : outcome.equals("paid") ? (entry.equals("scheduled-coupon") ? 4 : 2) : 1;
        assertEquals(wantState, fixture.status.get(), "the authoritative payment result determines cancellation vs paid vs pending");
        assertEquals(outcome.equals("closed") ? 1 : 0, fixture.cancellations.get());
        assertEquals(outcome.equals("paid") ? 1 : 0, fixture.paid.get());
        assertEquals(outcome.equals("closed") || outcome.equals("paid") ? 1 : 0, fixture.commits.get());
        verify(fixture.payments, times(1)).closeForOrderTimeout(900L, 41L, 1200);
    }
}
