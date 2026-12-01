package com.hmall.item.controller;

import com.hmall.common.exception.UnauthorizedException;
import com.hmall.common.utils.UserContext;
import com.hmall.item.domain.dto.MerchantCategoryCount;
import com.hmall.item.mapper.ItemMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MerchantCatalogStatsControllerTest {
    private final ItemMapper items = mock(ItemMapper.class);
    private final MerchantCatalogStatsController controller = new MerchantCatalogStatsController(items);

    @AfterEach
    void clearIdentity() {
        UserContext.removeUser();
    }

    @Test
    void refusesToQueryWithoutMerchantIdentity() {
        assertThrows(UnauthorizedException.class, controller::categoryDistribution);
        UserContext.setUser(0L);
        assertThrows(UnauthorizedException.class, controller::categoryDistribution);
        verifyNoInteractions(items);
    }

    @Test
    void alwaysUsesTheAuthenticatedMerchant() {
        MerchantCategoryCount count = new MerchantCategoryCount();
        count.setName("上衣");
        count.setItemCount(2L);
        UserContext.setUser(41L);
        when(items.countMerchantItemsByCategory(41L)).thenReturn(List.of(count));

        assertEquals(List.of(count), controller.categoryDistribution());
        verify(items).countMerchantItemsByCategory(41L);
    }
}
