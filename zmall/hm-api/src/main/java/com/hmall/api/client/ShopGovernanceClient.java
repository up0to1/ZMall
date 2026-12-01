package com.hmall.api.client;
import com.hmall.api.dto.ShopGovernanceDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;
@FeignClient(value="social-service", contextId="shopGovernanceClient")
public interface ShopGovernanceClient {
 @GetMapping("/shop/internal/governance/{merchantId}") ShopGovernanceDTO status(@PathVariable("merchantId") Long merchantId);
}
