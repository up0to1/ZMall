package com.hmall.trade.service;

import com.hmall.common.utils.UserContext;
import com.hmall.common.exception.UnauthorizedException;
import com.hmall.trade.controller.OrderController;
import org.springframework.web.bind.annotation.PutMapping;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class OrderControllerOwnershipTest {
    private final IOrderService orderService = mock(IOrderService.class);
    private final OrderController controller = new OrderController(orderService);

    @AfterEach
    void clearUser() {
        UserContext.removeUser();
    }

    @Test
    void userFacingPurchaseHistoryLookupRejectsAnotherUser() {
        UserContext.setUser(41L);

        assertThrows(UnauthorizedException.class, () -> controller.queryUserOrderItemIds(99L));

        verify(orderService, never()).queryUserOrderItemIds(99L);
    }

    @Test
    void userFacingPurchaseHistoryUsesCurrentAuthenticatedUser() {
        UserContext.setUser(41L);
        when(orderService.queryUserOrderItemIds(41L)).thenReturn(Collections.emptyList());

        controller.queryUserOrderItemIds(41L);

        verify(orderService).queryUserOrderItemIds(41L);
    }

    @Test
    void internalPurchaseHistoryHelperUsesExplicitServiceSubject() {
        when(orderService.queryUserOrderItemIds(99L)).thenReturn(Collections.emptyList());

        controller.queryUserOrderItemIdsInternal(99L);

        verify(orderService).queryUserOrderItemIds(99L);
    }

    @Test
    void paymentStatusMutationIsNotMappedToAConsumerRoute() throws Exception {
        PutMapping mapping = OrderController.class.getMethod("markOrderPaySuccess", Long.class)
                .getAnnotation(PutMapping.class);

        assertArrayEquals(new String[]{"/internal/{id}/pay"}, mapping.value());
    }

    @Test
    void unauthenticatedConsumerCannotCancelAnOrder() {
        UserContext.removeUser();

        assertThrows(UnauthorizedException.class, () -> controller.cancelOrder(901L));

        verify(orderService, never()).cancelOrder(901L);
    }
}
