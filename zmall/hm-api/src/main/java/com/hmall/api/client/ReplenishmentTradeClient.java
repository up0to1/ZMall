package com.hmall.api.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Map;

/** Private item-service to trade-service SKU sales contract. */
@FeignClient(contextId = "replenishmentTradeClient", value = "trade-service")
public interface ReplenishmentTradeClient {
    @GetMapping("/orders/internal/replenishment/sales")
    Map<String, Object> querySkuSales(@RequestParam("merchantId") long merchantId,
                                      @RequestParam("days") int days);
}
