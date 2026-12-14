package com.hmall.api.client;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.*;

@FeignClient(value="trade-service", contextId="mallworkBuyerCheckout")
public interface BuyerCheckoutClient {
    @PostMapping("/orders/internal/mallwork-buyer-directory")
    JsonNode orders(@RequestHeader("user-info") String verifiedBuyer, @RequestBody JsonNode form);

    @PostMapping("/orders/internal/mallwork-buyer-returns")
    JsonNode returns(@RequestHeader("user-info") String verifiedBuyer, @RequestBody JsonNode form);

    @GetMapping("/orders/internal/buyer-checkout/{reference}")
    JsonNode status(@RequestHeader("user-info") String verifiedBuyer,@PathVariable("reference") String reference);
    @PostMapping("/orders/buyer-preview")
    JsonNode preview(@RequestHeader("user-info") String verifiedBuyer, @RequestBody JsonNode form);
    @PostMapping("/orders/buyer-confirm")
    Long confirm(@RequestHeader("user-info") String verifiedBuyer, @RequestBody JsonNode form);

    @PutMapping("/orders/internal/mallwork-buyer-aftersales/{id}/{packageId}/{action}")
    void aftersales(@RequestHeader("user-info") String verifiedBuyer, @PathVariable("id") Long orderId,
                    @PathVariable("packageId") Long packageId, @PathVariable("action") String action,
                    @RequestParam("expectedStatus") int expectedStatus);
}
