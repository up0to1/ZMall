package com.hmall.api.client;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;
public interface MerchantReferenceClient {
 @FeignClient(value="item-service",contextId="merchantItemReferences") interface Item {
  @GetMapping("/items/internal/governance/{id}/references") Long count(@PathVariable("id") Long id);
  @PutMapping("/items/internal/governance/{id}/unlist") void unlist(@PathVariable("id") Long id);
 }
 @FeignClient(value="trade-service",contextId="merchantTradeReferences") interface Trade { @GetMapping("/orders/internal/governance/{id}/references") Long count(@PathVariable("id") Long id); }
 @FeignClient(value="pay-service",contextId="merchantPayReferences") interface Pay { @GetMapping("/pay-orders/internal/governance/{id}/references") Long count(@PathVariable("id") Long id); }
}
