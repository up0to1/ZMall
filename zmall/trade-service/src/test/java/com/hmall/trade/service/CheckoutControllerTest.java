package com.hmall.trade.service;

import com.hmall.trade.controller.OrderController;
import com.hmall.trade.controller.CheckoutExceptionAdvice;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CheckoutControllerTest {
    @Test void malformedNewCheckoutBodyReturnsValidationErrorNotServerFailure() throws Exception {
        var controller=new OrderController(mock(IOrderService.class));
        var mvc=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new CheckoutExceptionAdvice(),new com.hmall.common.advice.CommonExceptionAdvice()).build();
        mvc.perform(post("/orders").header("Idempotency-Key","checkout-test-key-0001").contentType("application/json").content("{\"paymentType\":{},\"details\":[]}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("CHECKOUT_INVALID"));
    }
    @Test void missingCheckoutCannotFallBackToProductStock() throws Exception {
        IOrderService old=mock(IOrderService.class);
        var mvc=MockMvcBuilders.standaloneSetup(new OrderController(old)).setControllerAdvice(new CheckoutExceptionAdvice()).build();
        mvc.perform(post("/orders").contentType("application/json").content("{\"paymentType\":3,\"details\":[]}"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(old);
    }
    @Test void enabledFeatureWithoutWiredIdempotentServiceFailsClosed() throws Exception {
        var controller=new OrderController(mock(IOrderService.class));
        var mvc=MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new CheckoutExceptionAdvice(),new com.hmall.common.advice.CommonExceptionAdvice()).build();
        mvc.perform(post("/orders").header("Idempotency-Key","checkout-test-key-0001").contentType("application/json").content("{\"paymentType\":3,\"details\":[]}"))
                .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.errorCode").value("CHECKOUT_UNCONFIRMED"));
    }

    @Test void keyedLegacyRequestUsesDurableCheckoutWhenEnabled() throws Exception {
        IOrderService orders = mock(IOrderService.class);
        CheckoutService checkout = mock(CheckoutService.class);
        String key = "checkout-test-key-0001";
        when(checkout.submit(any(), eq(key))).thenReturn(901L);
        var controller = new OrderController(orders);
        ReflectionTestUtils.setField(controller, "checkout", checkout);

        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/orders").header("Idempotency-Key", key).contentType("application/json")
                        .content("{\"paymentType\":3,\"details\":[]}"))
                .andExpect(status().isOk()).andExpect(content().string("901"));
        verifyNoInteractions(orders);
    }

    @Test void legacyCheckoutRefusesToWriteWhenDecisionJournalIsUnavailable() {
        var requests = mock(CheckoutRequestStore.class);
        var transaction = mock(IdempotentCheckoutTransaction.class);
        var fence = mock(CheckoutAttemptFence.class);
        var checkout = new CheckoutService(requests, transaction, fence);
        var journal = mock(SeataDecisionJournal.class);
        ReflectionTestUtils.setField(checkout, "journal", journal);
        when(journal.isReadable()).thenReturn(false);

        assertThrows(CheckoutException.class, () -> checkout.submitLegacy(null, "checkout-test-key-0001"));
        verifyNoInteractions(requests, transaction, fence);
    }
}
