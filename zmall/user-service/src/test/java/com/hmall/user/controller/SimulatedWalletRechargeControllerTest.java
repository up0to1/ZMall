package com.hmall.user.controller;

import com.hmall.api.dto.WalletRechargeDTO;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.user.service.IBodyProfileService;
import com.hmall.user.service.IUserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class SimulatedWalletRechargeControllerTest {
    private final IUserService userService = mock(IUserService.class);
    private final UserController controller = new UserController(userService, mock(IBodyProfileService.class));

    @AfterEach
    void clearUserContext() {
        UserContext.removeUser();
    }

    @Test
    void simulatedWalletRechargeIsDisabledByDefault() {
        UserContext.setUser(812L);

        assertThrows(ForbiddenException.class, () -> controller.recharge(request()));

        verify(userService, never()).rechargeWalletForSimulation(org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.any(WalletRechargeDTO.class));
    }

    @Test
    void explicitDevelopmentOptInUsesTheLedgerBackedService() {
        UserContext.setUser(812L);
        ReflectionTestUtils.setField(controller, "simulatedWalletRechargeEnabled", true);
        WalletRechargeDTO request = request();

        controller.recharge(request);

        verify(userService).rechargeWalletForSimulation(812L, request);
    }

    private WalletRechargeDTO request() {
        WalletRechargeDTO dto = new WalletRechargeDTO();
        dto.setAmount(500);
        dto.setRechargeKey("topup-42");
        return dto;
    }
}
