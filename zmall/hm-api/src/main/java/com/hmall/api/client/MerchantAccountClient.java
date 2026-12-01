package com.hmall.api.client;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;
@FeignClient(value="user-service", contextId="merchantAccountClient")
public interface MerchantAccountClient {
 @GetMapping("/users/internal/governance/{id}/references") Long references(@PathVariable("id") Long id);
 @GetMapping("/users/internal/governance/{id}") Integer role(@PathVariable("id") Long id);
 @PutMapping("/users/internal/governance/{id}/merchant") void convert(@PathVariable("id") Long id);
}
