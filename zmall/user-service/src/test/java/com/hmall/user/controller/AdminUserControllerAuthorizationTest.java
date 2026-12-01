package com.hmall.user.controller;

import com.hmall.common.exception.ForbiddenException;
import com.hmall.user.domain.dto.AdminUserCreateFormDTO;
import com.hmall.user.service.AdminUserService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class AdminUserControllerAuthorizationTest {
    private final AdminUserService service = mock(AdminUserService.class);
    private final AdminUserController controller = new AdminUserController(service);

    @Test
    void consumerAndMissingRolesCannotCallPlatformUserAdministration() {
        assertThrows(ForbiddenException.class, () -> controller.page(1, 1, 10, null, null, null));
        assertThrows(ForbiddenException.class, () -> controller.create(1, new AdminUserCreateFormDTO()));
        assertThrows(ForbiddenException.class, () -> controller.erase(2, 9L, 42L));
        assertThrows(ForbiddenException.class, () -> controller.page(null, 1, 10, null, null, null));

        verify(service, never()).create(org.mockito.ArgumentMatchers.any());
        verify(service, never()).erase(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void platformAdminMayDelegatePermanentErasureToTheGuardedService() {
        controller.erase(3, 9L, 42L);

        verify(service).erase(9L, 42L);
    }
}
