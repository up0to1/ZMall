package com.hmall.item.controller;

import com.hmall.common.utils.UserContext;
import com.hmall.item.inventory.StrictQuantityDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.hmall.item.replenishment.MerchantReplenishmentService;
import lombok.Data;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Map;

/** Merchant-facing replenishment and procurement screens; ZMall remains the business authority. */
@RestController
@RequestMapping("/items/admin/replenishment")
public class MerchantReplenishmentController {
    private final MerchantReplenishmentService service;

    public MerchantReplenishmentController(MerchantReplenishmentService service) {
        this.service = service;
    }

    @Data
    public static class PolicyRequest {
        private Long skuScopeId = 0L;
        @JsonDeserialize(using = StrictQuantityDeserializer.class)
        private Integer safetyStockQty;
        @JsonDeserialize(using = StrictQuantityDeserializer.class)
        private Integer leadTimeDays;
        @JsonDeserialize(using = StrictQuantityDeserializer.class)
        private Integer targetCoverageDays;
        private Long expectedRevision;
    }

    @Data
    public static class PurchaseRequest {
        private Long skuId;
        @JsonDeserialize(using = StrictQuantityDeserializer.class)
        private Integer orderedQty;
        private LocalDateTime etaAt;
    }

    @Data
    public static class CancelRequest {
        private Long expectedRevision;
    }

    @Data
    public static class ReceiptAllocationRequest {
        private String purchaseId;
        private String purchaseLineId;
        private String receiptLineId;
        @JsonDeserialize(using = StrictQuantityDeserializer.class)
        private Integer quantity;
        private Long expectedPurchaseRevision;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        return service.overview(requireMerchant());
    }

    @GetMapping("/purchases")
    public Map<String, Object> purchases() {
        return Map.of("items", service.purchases(requireMerchant()));
    }

    @GetMapping("/receipts")
    public Map<String, Object> receipts() {
        return Map.of("items", service.receipts(requireMerchant()));
    }

    @PutMapping("/policies")
    public Map<String, Object> setPolicy(@RequestHeader("Idempotency-Key") String operationKey,
                                         @RequestBody PolicyRequest request) {
        long actor = requireMerchant();
        if (request == null || request.getSkuScopeId() == null || request.getExpectedRevision() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "补货策略缺少版本或规格范围");
        }
        return service.setPolicy(actor, actor, request.getSkuScopeId(), request.getSafetyStockQty(),
                request.getLeadTimeDays(), request.getTargetCoverageDays(),
                request.getExpectedRevision(), operationKey);
    }

    @PostMapping("/purchases")
    public Map<String, Object> registerPurchase(@RequestHeader("Idempotency-Key") String operationKey,
                                                 @RequestBody PurchaseRequest request) {
        long actor = requireMerchant();
        if (request == null || request.getSkuId() == null || request.getOrderedQty() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "采购单缺少规格或数量");
        }
        return service.registerPurchase(actor, actor, request.getSkuId(), request.getOrderedQty(),
                request.getEtaAt(), operationKey);
    }

    @PostMapping("/purchases/{purchaseId}/cancel")
    public Map<String, Object> cancelPurchase(@PathVariable String purchaseId,
                                               @RequestHeader("Idempotency-Key") String operationKey,
                                               @RequestBody CancelRequest request) {
        long actor = requireMerchant();
        if (request == null || request.getExpectedRevision() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "采购单缺少预期版本");
        }
        return service.cancelPurchase(actor, actor, purchaseId, request.getExpectedRevision(), operationKey);
    }

    @PostMapping("/receipt-allocations")
    public Map<String, Object> allocateReceipt(@RequestHeader("Idempotency-Key") String operationKey,
                                                @RequestBody ReceiptAllocationRequest request) {
        long actor = requireMerchant();
        if (request == null || request.getPurchaseId() == null || request.getPurchaseLineId() == null
                || request.getReceiptLineId() == null || request.getQuantity() == null
                || request.getExpectedPurchaseRevision() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "收货分配信息不完整");
        }
        return service.allocateReceipt(actor, actor, request.getPurchaseId(), request.getPurchaseLineId(),
                request.getReceiptLineId(), request.getQuantity(), request.getExpectedPurchaseRevision(), operationKey);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("code", "validation", "message", error.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> conflict(IllegalStateException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("code", "conflict", "message", error.getMessage()));
    }

    private long requireMerchant() {
        Long merchantId = UserContext.getUser();
        if (merchantId == null || merchantId <= 0) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要商家登录");
        }
        return merchantId;
    }
}
