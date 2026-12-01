package com.hmall.api.config;

import com.hmall.api.client.ItemClient;
import com.hmall.api.client.fallback.ItemClientFallbackFactory;
import com.hmall.common.exception.CommonException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AiDashboardFallbackTest {
    @Test
    void unavailableCatalogDoesNotReturnZeroAiMetrics() {
        ItemClient unavailable = new ItemClientFallbackFactory().create(new IllegalStateException("test outage"));

        assertEquals(503, assertThrows(CommonException.class, unavailable::getAiModelStatsOverview).getCode());
        assertEquals(503, assertThrows(CommonException.class, () -> unavailable.getAiStatsTrend(7)).getCode());
        assertEquals(503, assertThrows(CommonException.class, unavailable::getAiRatingDist).getCode());
    }
}
