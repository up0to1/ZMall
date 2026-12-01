package com.hmall.dashboard.service;

import com.hmall.api.client.TradeClient;
import com.hmall.api.client.fallback.TradeClientFallbackFactory;
import com.hmall.api.vo.SeckillItemVO;
import com.hmall.common.exception.CommonException;
import com.hmall.dashboard.domain.dto.SeckillStatsDTO;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DashboardSeckillStatsTest {
    @Test
    void usesPaidUnitsEvenWhenRedisHasMoreInventoryReserved() {
        TradeClient trade = mock(TradeClient.class);
        SeckillItemVO item = activity(3, 1L);
        item.setRedisStock(0);
        when(trade.listSeckillItems()).thenReturn(List.of(item));

        SeckillStatsDTO stats = new DashboardService(trade, null, null).getSeckillStats().get(0);

        assertEquals(3, stats.getTotalStock());
        assertEquals(1L, stats.getSoldCount());
        assertEquals(33.33, stats.getSellOutRate());
    }

    @Test
    void distinguishesZeroSalesFromAnUnknownCountAndAnEmptyStore() {
        TradeClient trade = mock(TradeClient.class);
        when(trade.listSeckillItems()).thenReturn(List.of(activity(3, 0L), activity(3, null), activity(0, 0L)))
                .thenReturn(List.of());
        DashboardService dashboard = new DashboardService(trade, null, null);
        List<SeckillStatsDTO> stats = dashboard.getSeckillStats();
        assertEquals(0L, stats.get(0).getSoldCount());
        assertEquals(0.0, stats.get(0).getSellOutRate());
        assertNull(stats.get(1).getSoldCount());
        assertNull(stats.get(1).getSellOutRate());
        assertNull(stats.get(2).getSellOutRate());
        assertTrue(dashboard.getSeckillStats().isEmpty());
    }

    @Test
    void upstreamFailureIsNotAStoreWithNoActivities() {
        TradeClient unavailable = new TradeClientFallbackFactory().create(new IllegalStateException("test timeout"));
        assertEquals(503, assertThrows(CommonException.class,
                () -> new DashboardService(unavailable, null, null).getSeckillStats()).getCode());
    }

    private SeckillItemVO activity(int stock, Long paid) {
        SeckillItemVO item = new SeckillItemVO();
        item.setSeckillStock(stock);
        item.setPaidSoldCount(paid);
        return item;
    }
}
