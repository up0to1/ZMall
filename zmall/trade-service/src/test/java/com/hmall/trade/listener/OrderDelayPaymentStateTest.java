package com.hmall.trade.listener;

import com.hmall.api.client.PayClient;
import com.hmall.api.client.fallback.PayClientFallbackFactory;
import com.hmall.trade.service.AutomaticTimeoutFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class OrderDelayPaymentStateTest {
    final AutomaticTimeoutFixture fixture = new AutomaticTimeoutFixture();
    final PayClient payments = fixture.payments;
    final OrderDelayMessageListener listener = fixture.listener(payments);

    // A default cancellation branch would release stock for an unconfirmed remote debit.
    @ParameterizedTest @ValueSource(ints = {0, 1, 4, 5, 99})
    void unconfirmedPaymentRemainsPendingWithoutCancellationOrImmediateRequeue(int status) {
        when(payments.closeForOrderTimeout(900L, 41L, 1200)).thenReturn(status);
        assertDoesNotThrow(() -> listener.listenOrderDelayMessage(900L));
        assertEquals(1, fixture.status.get());
        verify(payments, times(1)).closeForOrderTimeout(900L, 41L, 1200);
        verify(fixture.timeouts).sendConfirmedDelay(com.hmall.common.constants.MqConstants.DELAY_EXCHANGE_NAME,
                com.hmall.common.constants.MqConstants.DELAY_ORDER_KEY, 900L, 60_000);
    }

    @Test void aNullPaymentStatusIsUnconfirmedAndDoesNotCauseARedeliveryLoop() {
        when(payments.closeForOrderTimeout(900L, 41L, 1200)).thenReturn(null);
        assertDoesNotThrow(() -> listener.listenOrderDelayMessage(900L));
        assertEquals(1, fixture.status.get());
    }

    @Test void aThrownPaymentQueryFailureDoesNotCancelOrEscapeForImmediateRedelivery() {
        when(payments.closeForOrderTimeout(900L, 41L, 1200)).thenThrow(new IllegalStateException("payment service unavailable"));
        assertDoesNotThrow(() -> listener.listenOrderDelayMessage(900L));
        assertEquals(1, fixture.status.get());
    }

    @Test void theRealUnavailablePayClientFallbackDoesNotCancelOrTriggerImmediateRedelivery() {
        PayClient fallback = new PayClientFallbackFactory().create(new IllegalStateException("lost payment query reply"));
        OrderDelayMessageListener fallbackListener = fixture.listener(fallback);
        assertDoesNotThrow(() -> fallbackListener.listenOrderDelayMessage(900L));
        assertEquals(1, fixture.status.get());
    }

    @Test void aCommittedPaymentClosureAllowsCancellationAndInventoryRelease() {
        when(payments.closeForOrderTimeout(900L, 41L, 1200)).thenReturn(2);
        listener.listenOrderDelayMessage(900L);
        assertEquals(5, fixture.status.get());
        assertEquals(1, fixture.cancellations.get());
        assertEquals(0, fixture.paid.get());
    }

    @Test void confirmedSuccessRetainsTheExistingPaymentNotificationPath() {
        when(payments.closeForOrderTimeout(900L, 41L, 1200)).thenReturn(3);
        listener.listenOrderDelayMessage(900L);
        assertEquals(2, fixture.status.get());
        assertEquals(1, fixture.paid.get());
        assertEquals(0, fixture.cancellations.get());
    }
}
