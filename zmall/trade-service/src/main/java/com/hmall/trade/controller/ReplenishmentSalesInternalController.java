package com.hmall.trade.controller;

import com.hmall.trade.service.ReplenishmentSalesReadService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

/** Private service-to-service endpoint. Gateway policy denies external /orders/internal routes. */
@RestController
@RequestMapping("/orders/internal/replenishment")
public class ReplenishmentSalesInternalController {
    private final ReplenishmentSalesReadService sales;

    public ReplenishmentSalesInternalController(ReplenishmentSalesReadService sales) {
        this.sales = sales;
    }

    @GetMapping("/sales")
    public Map<String, Object> sales(@RequestParam("merchantId") long merchantId,
                                     @RequestParam(defaultValue = "30") int days) {
        try {
            return sales.sales(merchantId, days);
        } catch (IllegalStateException pending) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SKU 销量事实待核验");
        } catch (IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效销量查询范围");
        }
    }
}
