package com.hmall.item.controller;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.common.utils.UserContext;
import com.hmall.item.inventory.InventoryAuthorizationException;
import com.hmall.item.inventory.InventoryConflictException;
import com.hmall.item.inventory.InventoryReceiptService;
import com.hmall.item.inventory.StrictQuantityDeserializer;
import lombok.Data;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.Map;

/** Merchant-only gateway path, using the authenticated gateway identity and database ownership. */
@RestController
@RequestMapping("/items/admin/inventory")
public class InventoryReceiptController {
    private final InventoryReceiptService receipts;

    public InventoryReceiptController(InventoryReceiptService receipts) { this.receipts = receipts; }

    @Data
    public static class ReceiptRequest {
        private Long skuId;
        @JsonDeserialize(using = StrictQuantityDeserializer.class)
        private Integer quantity;
    }

    @PostMapping("/receipts")
    public InventoryCommandResultDTO receive(@RequestHeader("Idempotency-Key") String key,
                                             @RequestBody ReceiptRequest request) {
        Long actor = UserContext.getUser();
        if (actor == null) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "需要商家登录");
        return receipts.receive(actor, key, request.getSkuId(), request.getQuantity());
    }

    @ExceptionHandler(InventoryAuthorizationException.class)
    public ResponseEntity<Map<String, String>> forbidden(InventoryAuthorizationException error) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "forbidden", "message", error.getMessage()));
    }

    @ExceptionHandler(InventoryConflictException.class)
    public ResponseEntity<Map<String, String>> conflict(InventoryConflictException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "conflict", "message", error.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid(IllegalArgumentException error) {
        return ResponseEntity.badRequest().body(Map.of("code", "validation", "message", error.getMessage()));
    }
}
