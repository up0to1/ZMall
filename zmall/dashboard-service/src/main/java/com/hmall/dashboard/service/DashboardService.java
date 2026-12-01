package com.hmall.dashboard.service;

import com.hmall.api.client.ItemClient;
import com.hmall.api.client.SocialClient;
import com.hmall.api.client.TradeClient;
import com.hmall.api.dto.AiModelStatsDTO;
import com.hmall.api.dto.AiRatingDistDTO;
import com.hmall.api.dto.AiTaskTrendDTO;
import com.hmall.api.dto.FansStatsDTO;
import com.hmall.api.dto.OrderStatsDTO;
import com.hmall.api.dto.SalesTrendDTO;
import com.hmall.api.dto.TopItemDTO;
import com.hmall.api.vo.SeckillItemVO;
import com.hmall.common.exception.CommonException;
import com.hmall.dashboard.domain.dto.DashboardDTO;
import com.hmall.dashboard.domain.dto.SeckillStatsDTO;
import feign.FeignException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class DashboardService {

    private final TradeClient tradeClient;
    private final SocialClient socialClient;
    private final ItemClient itemClient;

    public DashboardDTO getTodayOverview() {
        OrderStatsDTO apiStats = tradeClient.getMerchantOrderStats();
        FansStatsDTO fansStats = socialClient.getFansStats();

        DashboardDTO dto = new DashboardDTO();
        dto.setTodayOrders(apiStats.getTodayNew());
        dto.setTodaySales(apiStats.getTodaySales());
        dto.setPendingShip(apiStats.getPendingShip());
        dto.setTotalItems(itemClient.countByStatus(1));
        dto.setTotalFans(fansStats.getTotalFans());
        dto.setTodayNewFans(fansStats.getTodayNew());
        dto.setSeckillRate(0.0);
        return dto;
    }

    public List<SalesTrendDTO> getSalesTrend(Integer days) {
        return tradeClient.getSalesTrend(days);
    }

    public List<TopItemDTO> getTopItems(Integer limit) {
        return tradeClient.getTopItems(limit);
    }

    public List<SeckillStatsDTO> getSeckillStats() {
        List<SeckillItemVO> items = tradeClient.listSeckillItems();
        if (items == null) throw new CommonException("无法读取秒杀活动", 503);
        return items.stream().map(item -> {
            SeckillStatsDTO stats = new SeckillStatsDTO();
            stats.setItemId(item.getItemId());
            stats.setItemName(item.getItemName());
            Integer stock = item.getSeckillStock();
            Long sold = item.getPaidSoldCount();
            stats.setTotalStock(stock);
            stats.setSoldCount(sold);
            if (stock != null && stock > 0 && sold != null) {
                stats.setSellOutRate(Math.round(sold * 10_000.0 / stock) / 100.0);
            }
            return stats;
        }).collect(Collectors.toList());
    }

    // ========== AI 数据看板（阶段一：AI 模特图指标），透传 item-service ==========

    public AiModelStatsDTO getAiOverview() {
        return readAiStats(itemClient::getAiModelStatsOverview);
    }

    public List<AiTaskTrendDTO> getAiTrend(Integer days) {
        return readAiStats(() -> itemClient.getAiStatsTrend(days));
    }

    public List<AiRatingDistDTO> getAiRatingDist() {
        return readAiStats(itemClient::getAiRatingDist);
    }

    private <T> T readAiStats(Supplier<T> read) {
        try {
            return read.get();
        } catch (FeignException failure) {
            throw new CommonException("商品服务暂不可用，无法读取 AI 统计", failure, 503);
        }
    }
}
