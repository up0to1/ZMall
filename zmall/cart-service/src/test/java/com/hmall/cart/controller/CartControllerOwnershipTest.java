package com.hmall.cart.controller;

import com.hmall.cart.domain.po.Cart;
import com.hmall.cart.service.ICartService;
import com.hmall.common.exception.UnauthorizedException;
import com.hmall.common.utils.UserContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CartControllerOwnershipTest {
    private final ICartService cartService = mock(ICartService.class);
    private final CartController controller = new CartController(cartService,
            mock(com.hmall.cart.service.OutfitCartAcceptanceService.class));

    @AfterEach
    void clearUser() {
        UserContext.removeUser();
    }

    @Test
    void cartItemLookupCannotOverrideAuthenticatedUser() {
        UserContext.setUser(41L);

        assertThrows(UnauthorizedException.class, () -> controller.queryMyCartItemIds(99L));

        verify(cartService, never()).queryMyCartItemIds(99L);
    }

    @Test
    void deletingCartEntryRequiresCurrentOwnership() {
        UserContext.setUser(41L);
        when(cartService.getById(7L)).thenReturn(new Cart().setId(7L).setUserId(99L));

        assertThrows(UnauthorizedException.class, () -> controller.deleteCartItem(7L));

        verify(cartService, never()).removeById(7L);
    }

    @Test
    void updatingCartEntryRequiresCurrentOwnership() {
        UserContext.setUser(41L);
        when(cartService.getById(7L)).thenReturn(new Cart().setId(7L).setUserId(99L));

        assertThrows(UnauthorizedException.class,
                () -> controller.updateCart(new Cart().setId(7L).setNum(2)));

        verify(cartService, never()).updateById(any(Cart.class));
    }

}
