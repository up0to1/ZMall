package com.hmall.trade.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.TextNode;
import com.hmall.api.dto.BuyerReturnCommand;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.trade.service.CheckoutException;
import com.hmall.trade.service.ReturnCasePaymentReviewService;
import com.hmall.trade.service.ReturnCasePaymentReviewService.Decision;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/orders/admin/return-payment-reviews")
@RequiredArgsConstructor
public class ReturnCasePaymentReviewController {
    private final ReturnCasePaymentReviewService reviews;
    private final ObjectMapper json;

    @GetMapping
    public ResponseEntity<?> list(@RequestParam(value = "after", defaultValue = "0") String after,
                                  @RequestParam(value = "resolved", defaultValue = "false") boolean resolved) {
        var page = reviews.list("0".equals(after) ? 0 : BuyerReturnCommand.id(TextNode.valueOf(after)), resolved);
        var rows = page.getReviews().stream().map(row -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("case_id", Long.toString(row.getCaseId()));
            item.put("order_id", Long.toString(row.getOrderId()));
            item.put("package_id", Long.toString(row.getPackageId()));
            item.put("merchant_id", Long.toString(row.getMerchantId()));
            item.put("reason", row.getReason());
            item.put("version", JsonNodeFactory.instance.numberNode(row.getVersion()));
            item.put("created_at", row.getCreatedAt().toString());
            if (row.getDecision() != null) {
                item.put("decision", row.getDecision());
                item.put("note", row.getNote());
                item.put("actor_id", row.getActorId().toString());
                item.put("resolved_at", row.getResolvedAt().toString());
            }
            return item;
        }).collect(Collectors.toList());
        return ReturnCaseController.ok(Map.of("reviews", rows, "has_more", page.isHasMore()));
    }

    @PostMapping(value = "/{caseId}/resolve", consumes = "application/json")
    public ResponseEntity<?> resolve(@PathVariable("caseId") String caseId, @RequestBody byte[] body) throws IOException {
        var form = ReturnCaseController.parse(json, body);
        BuyerReturnCommand.fields(form, Set.of("approved", "version", "decision", "note"));
        BuyerReturnCommand.approved(form);
        if (!form.path("note").isTextual() || !form.path("decision").isTextual()) throw new IllegalArgumentException();
        reviews.resolve(BuyerReturnCommand.id(TextNode.valueOf(caseId)), BuyerReturnCommand.version(form.path("version")),
                Decision.valueOf(form.path("decision").textValue()), form.path("note").textValue());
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
        return ReturnCaseController.failed(400, "RETURN_PAYMENT_REVIEW_INVALID");
    }
}
