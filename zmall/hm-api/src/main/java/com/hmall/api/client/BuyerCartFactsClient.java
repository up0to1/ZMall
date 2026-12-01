package com.hmall.api.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import java.util.List;

@FeignClient(value="cart-service", contextId="mallworkBuyerCartFacts")
public interface BuyerCartFactsClient {
    @GetMapping("/carts/internal/user/{userId}/item-ids")
    List<Long> productIds(@PathVariable("userId") Long userId);
}
