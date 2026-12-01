package com.hmall.pay.controller;

import com.hmall.common.utils.UserContext;
import com.hmall.pay.service.IPayOrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PayControllerOwnershipTest {
    private final IPayOrderService payOrderService = mock(IPayOrderService.class);
    private final PayController controller = new PayController(payOrderService);

    @AfterEach
    void clearUser() {
        UserContext.removeUser();
    }

    @Test
    void consumerPaymentHistoryUsesCurrentUserScopedServiceQuery() {
        UserContext.setUser(41L);
        when(payOrderService.queryPayOrdersForCurrentUser()).thenReturn(Collections.emptyList());

        controller.queryPayOrders();

        verify(payOrderService).queryPayOrdersForCurrentUser();
    }

    @Test
    void consumerBusinessOrderLookupUsesCurrentUserScopedServiceQuery() {
        UserContext.setUser(41L);

        controller.queryPayOrderByBizOrderNo(900L);

        verify(payOrderService).queryPayOrderForCurrentUser(900L);
    }
}
