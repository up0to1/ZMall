package com.hmall.user.controller;

import com.hmall.common.exception.UnauthorizedException;
import com.hmall.common.utils.UserContext;
import com.hmall.user.service.IWardrobeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class WardrobeControllerOwnershipTest {
    private final IWardrobeService wardrobeService = mock(IWardrobeService.class);
    private final WardrobeController controller = new WardrobeController(wardrobeService);

    @AfterEach
    void clearUser() {
        UserContext.removeUser();
    }

    @Test
    void userFacingItemLookupCannotOverrideAuthenticatedUser() {
        UserContext.setUser(41L);

        assertThrows(UnauthorizedException.class, () -> controller.queryMyWardrobeItemIds(99L));

        verifyNoInteractions(wardrobeService);
    }
}
