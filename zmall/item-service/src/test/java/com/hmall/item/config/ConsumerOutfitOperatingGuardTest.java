package com.hmall.item.config;

import com.hmall.api.dto.AiOutfitRecordCreateDTO;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.item.controller.OutfitController;
import com.hmall.item.service.IAiOutfitRecordService;
import com.hmall.item.service.StoreOperatingGuard;
import com.hmall.item.service.impl.AiOutfitRecordServiceImpl;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ConsumerOutfitOperatingGuardTest {
    @AfterEach void clear() {
        UserContext.removeUser();
        RequestContextHolder.resetRequestAttributes();
    }

    @Test void consumerRecordCreationBypassesMerchantStoreRequirement() throws Throwable {
        StoreOperatingGuard stores = mock(StoreOperatingGuard.class);
        TransactionTemplate transactions = mock(TransactionTemplate.class);
        StoreOperatingWebConfig guard = new StoreOperatingWebConfig(stores, transactions);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(
                new MockHttpServletRequest("POST", "/items/admin/outfit/records")));
        ProceedingJoinPoint call = mock(ProceedingJoinPoint.class);
        when(call.getTarget()).thenReturn(new OutfitController(mock(IAiOutfitRecordService.class)));
        when(call.proceed()).thenReturn("saved");
        assertEquals("saved", guard.guardMerchantMutation(call));
        verifyNoInteractions(stores, transactions);
    }

    @Test void merchantProductMutationStillRequiresActiveStore() throws Throwable {
        StoreOperatingGuard stores = mock(StoreOperatingGuard.class);
        TransactionTemplate transactions = mock(TransactionTemplate.class);
        when(transactions.execute(any())).thenAnswer(invocation -> {
            org.springframework.transaction.support.TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(mock(org.springframework.transaction.TransactionStatus.class));
        });
        StoreOperatingWebConfig guard = new StoreOperatingWebConfig(stores, transactions);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(
                new MockHttpServletRequest("POST", "/items/admin")));
        UserContext.setUser(20L);
        doThrow(new ForbiddenException("店铺冻结")).when(stores).requireActive(20L);
        ProceedingJoinPoint call = mock(ProceedingJoinPoint.class);
        assertThrows(ForbiddenException.class, () -> guard.guardMerchantMutation(call));
        verify(call, never()).proceed();
    }

    @Test void consumerCannotWriteAnotherConsumersRecord() {
        UserContext.setUser(20L);
        AiOutfitRecordCreateDTO dto = new AiOutfitRecordCreateDTO();
        dto.setUserId(21L);
        AiOutfitRecordServiceImpl service = new AiOutfitRecordServiceImpl(null, null);
        assertThrows(ForbiddenException.class, () -> service.createRecord(dto));
    }
}
