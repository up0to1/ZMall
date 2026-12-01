package com.hmall.api.client;

import feign.Request;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;

import java.util.List;
import java.util.concurrent.TimeUnit;

@FeignClient(value = "trade-service", contextId = "shopActivityTradeClient",
        configuration = ShopActivityTradeClient.TimeoutConfiguration.class)
public interface ShopActivityTradeClient {
    @GetMapping("/orders/internal/shop-activity/recent-paid-buyers")
    List<Long> recentPaidBuyers();

    class TimeoutConfiguration {
        @Bean
        Request.Options shopActivityTimeouts() {
            return new Request.Options(750, TimeUnit.MILLISECONDS, 2, TimeUnit.SECONDS, false);
        }
    }
}
