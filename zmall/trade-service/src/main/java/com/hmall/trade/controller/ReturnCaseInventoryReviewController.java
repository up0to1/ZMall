package com.hmall.trade.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import com.hmall.api.dto.BuyerReturnCommand;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.trade.service.CheckoutException;
import com.hmall.trade.service.ReturnCaseInventoryReviewService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/orders")
public class ReturnCaseInventoryReviewController {
    private final ReturnCaseInventoryReviewService reviews;
    private final ObjectMapper json;

    public ReturnCaseInventoryReviewController(ReturnCaseInventoryReviewService reviews, ObjectMapper json) {
        this.reviews = reviews;
        this.json = json;
    }

    @PostMapping(value = "/merchant/{orderId}/packages/{packageId}/returns/inventory-explanation", consumes = "application/json")
    public ResponseEntity<?> explain(@PathVariable("orderId") long orderId, @PathVariable("packageId") long packageId,
                                     @RequestBody byte[] body) throws IOException {
        var form = ReturnCaseController.parse(json, body);
        BuyerReturnCommand.fields(form, Set.of("receipt_id", "note"));
        reviews.explain(orderId, packageId, BuyerReturnCommand.id(form.path("receipt_id")), note(form.path("note")));
        return ReturnCaseController.ok(Map.of("recorded", true));
    }

    @GetMapping("/admin/return-inventory-reviews")
    public ResponseEntity<?> list(@RequestParam(value = "after", defaultValue = "0") String after,
                                  @RequestParam(value = "closed", defaultValue = "false") boolean closed) {
        var page = reviews.list("0".equals(after) ? 0 : BuyerReturnCommand.id(TextNode.valueOf(after)), closed);
        var rows = page.getRows().stream().map(row -> {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("receipt_id", Long.toString(row.getReceiptId()));
            entry.put("order_id", Long.toString(row.getOrderId()));
            entry.put("package_id", Long.toString(row.getPackageId()));
            entry.put("merchant_id", Long.toString(row.getMerchantId()));
            entry.put("reason_code", row.getReasonCode());
            entry.put("explanation", row.getExplanation());
            entry.put("explained_at", row.getExplainedAt().toString());
            entry.put("closure_note", row.getClosureNote());
            entry.put("closed_by", row.getClosedBy() == null ? null : row.getClosedBy().toString());
            entry.put("closed_at", row.getClosedAt() == null ? null : row.getClosedAt().toString());
            return entry;
        }).collect(Collectors.toList());
        return ReturnCaseController.ok(Map.of("reviews", rows, "has_more", page.isHasMore()));
    }

    @PostMapping(value = "/admin/return-inventory-reviews/{receiptId}/close", consumes = "application/json")
    public ResponseEntity<?> close(@PathVariable("receiptId") String receiptId, @RequestBody byte[] body) throws IOException {
        var form = ReturnCaseController.parse(json, body);
        BuyerReturnCommand.fields(form, Set.of("approved", "note"));
        BuyerReturnCommand.approved(form);
        reviews.close(BuyerReturnCommand.id(TextNode.valueOf(receiptId)), note(form.path("note")));
        return ReturnCaseController.ok(Map.of("recorded", true));
    }

    @ExceptionHandler(CheckoutException.class)
    public ResponseEntity<?> conflict(CheckoutException error) {
        return ReturnCaseController.failed(error.getCode(), error.getErrorCode());
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<?> forbidden() {
        return ReturnCaseController.failed(403, "RETURN_NOT_ALLOWED");
    }

    @ExceptionHandler({IOException.class, IllegalArgumentException.class})
    public ResponseEntity<?> invalid() {
        return ReturnCaseController.failed(400, "RETURN_INVENTORY_REVIEW_INVALID");
    }

    private static String note(com.fasterxml.jackson.databind.JsonNode value) {
        if (!value.isTextual()) throw new IllegalArgumentException();
        return value.textValue();
    }
}
