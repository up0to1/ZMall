package com.hmall.trade.controller;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.TextNode;
import com.hmall.api.dto.BuyerReturnCommand;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.trade.service.CheckoutException;
import com.hmall.trade.service.ReturnCaseService;
import com.hmall.trade.service.ReturnReceiptLedger.BuyerHistory;
import com.hmall.trade.service.ReturnReceiptLedger.ReceiptView;
import com.hmall.trade.service.ReturnReceiptService;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/orders")
public class ReturnCaseController {
    private final ReturnCaseService cases;
    private final ReturnReceiptService receipts;
    private final ObjectMapper json;

    public ReturnCaseController(ReturnCaseService cases, ReturnReceiptService receipts, ObjectMapper json) {
        this.cases = cases;
        this.receipts = receipts;
        this.json = json;
    }

    public ResponseEntity<?> buyer(byte[] body) throws IOException {
        return buyer(body, null);
    }

    @PostMapping(value = {"/returns", "/internal/mallwork-buyer-returns"}, consumes = "application/json")
    public ResponseEntity<?> buyer(@RequestBody byte[] body,
                                   @RequestParam(value = "before", required = false) String before) throws IOException {
        BuyerReturnCommand command = BuyerReturnCommand.parse(parse(body));
        long order = command.getOrderId(), parcel = command.getPackageId();
        if (before != null && !Set.of("list", "refunds").contains(command.getAction())) throw new IllegalArgumentException();
        switch (command.getAction()) {
            case "list":
                return ok(overview(before == null ? cases.overview(order, parcel, false)
                        : cases.overview(order, parcel, false, cursor(before))));
            case "refunds":
                return ok(refundHistory(order, parcel, before == null ? receipts.buyerHistory(order, parcel)
                        : receipts.buyerHistory(order, parcel, cursor(before))));
            case "open":
                return updated(cases.open(order, parcel, command.getRequestKey(), command.getReason(), command.getLines()));
            case "waybill":
                return updated(cases.waybill(order, parcel, command.getCaseId(), command.getVersion(),
                        command.getCarrier(), command.getTrackingNumber()));
            case "withdraw":
                return updated(cases.withdraw(order, parcel, command.getCaseId(), command.getVersion()));
            default:
                throw new IllegalArgumentException();
        }
    }

    @GetMapping("/merchant/{orderId}/packages/{packageId}/returns")
    public ResponseEntity<?> merchant(@PathVariable("orderId") long orderId, @PathVariable("packageId") long packageId,
                                      @RequestParam(value = "before", required = false) String before) {
        return ok(overview(before == null ? cases.overview(orderId, packageId, true)
                : cases.overview(orderId, packageId, true, cursor(before))));
    }

    private static long cursor(String before) {
        return BuyerReturnCommand.id(TextNode.valueOf(before));
    }

    @PostMapping(value = "/merchant/{orderId}/packages/{packageId}/returns/decision", consumes = "application/json")
    public ResponseEntity<?> decide(@PathVariable("orderId") long orderId, @PathVariable("packageId") long packageId,
                                    @RequestBody byte[] body) throws IOException {
        var form = parse(body);
        BuyerReturnCommand.fields(form, Set.of("approved", "case_id", "version", "accept"));
        BuyerReturnCommand.approved(form);
        if (!form.path("accept").isBoolean()) throw new IllegalArgumentException();
        return updated(cases.decide(orderId, packageId, BuyerReturnCommand.id(form.path("case_id")),
                BuyerReturnCommand.version(form.path("version")), form.get("accept").booleanValue()));
    }

    @PostMapping(value = "/merchant/{orderId}/packages/{packageId}/returns/receipt", consumes = "application/json")
    public ResponseEntity<?> receive(@PathVariable("orderId") long orderId, @PathVariable("packageId") long packageId,
                                     @RequestBody byte[] body) throws IOException {
        var form = parse(body);
        BuyerReturnCommand.fields(form, Set.of("approved", "case_id", "version", "request_key", "lines"));
        BuyerReturnCommand.approved(form);
        return ok(receipt(receipts.receive(orderId, packageId, BuyerReturnCommand.id(form.path("case_id")),
                BuyerReturnCommand.version(form.path("version")), BuyerReturnCommand.key(form.path("request_key")),
                BuyerReturnCommand.lines(form.path("lines")))));
    }

    @GetMapping("/merchant/{orderId}/packages/{packageId}/returns/{caseId}/receipt")
    public ResponseEntity<?> receiptStatus(@PathVariable("orderId") long orderId, @PathVariable("packageId") long packageId,
                                           @PathVariable("caseId") long caseId, @RequestParam("request_key") String key) {
        return ok(receipt(receipts.status(orderId, packageId, caseId, key)));
    }

    @GetMapping("/merchant/{orderId}/packages/{packageId}/returns/receipts")
    public ResponseEntity<?> receiptHistory(@PathVariable("orderId") long orderId, @PathVariable("packageId") long packageId,
                                            @RequestParam(value = "before", required = false) String before) {
        var history = before == null ? receipts.merchantHistory(orderId, packageId)
                : receipts.merchantHistory(orderId, packageId, cursor(before));
        return ok(Map.of("truncated", history.isTruncated(), "receipt_batches", history.getBatches().stream().map(batch -> {
            var item = receiptFields(batch.getReceipt());
            item.put("case_id", Long.toString(batch.getCaseId()));
            item.put("request_key", batch.getRequestKey());
            item.put("inventory_status", batch.getInventoryStatus());
            item.put("inventory_review_status", batch.getReviewState());
            item.put("inventory_explanation", batch.getExplanation());
            item.put("inventory_closure_note", batch.getClosureNote());
            return item;
        }).collect(Collectors.toList())));
    }

    @ExceptionHandler(CheckoutException.class)
    public ResponseEntity<?> conflict(CheckoutException error) {
        return failed(error.getCode(), error.getErrorCode());
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<?> forbidden() {
        return failed(403, "RETURN_NOT_ALLOWED");
    }

    @ExceptionHandler({IOException.class, IllegalArgumentException.class, BadRequestException.class})
    public ResponseEntity<?> invalid() {
        return failed(400, "RETURN_CASE_INVALID");
    }

    private JsonNode parse(byte[] bytes) throws IOException {
        return parse(json, bytes);
    }

    static JsonNode parse(ObjectMapper json, byte[] bytes) throws IOException {
        if (bytes.length > 16384) throw new IllegalArgumentException();
        JsonNode data = json.reader().with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(bytes);
        if (data == null || !data.isObject()) throw new IllegalArgumentException();
        return data;
    }

    private static ResponseEntity<?> updated(ReturnCaseService.CaseView view) {
        return ok(Map.of("return_case", returnCase(view)));
    }

    private static Map<String, Object> overview(ReturnCaseService.PackageView view) {
        return Map.of("can_open", view.isCanOpen(), "truncated", view.isTruncated(),
                "available_lines", view.getAvailableLines().stream()
                        .map(line -> Map.of("order_detail_id", Long.toString(line.getOrderDetailId()),
                                "title", line.getTitle() == null ? "" : line.getTitle(),
                                "available_quantity", JsonNodeFactory.instance.numberNode(line.getAvailableQuantity())))
                        .collect(Collectors.toList()),
                "return_cases", view.getCases().stream().map(ReturnCaseController::returnCase).collect(Collectors.toList()));
    }

    static Map<String, Object> returnCase(ReturnCaseService.CaseView view) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("case_id", Long.toString(view.getId()));
        data.put("status", view.getStatus());
        data.put("version", JsonNodeFactory.instance.numberNode(view.getVersion()));
        data.put("reason", view.getReason());
        if (view.getClosureNote() != null) data.put("closure_note", view.getClosureNote());
        data.put("carrier", view.getCarrier());
        data.put("tracking_number", view.getTrackingNumber());
        data.put("created_at", view.getCreatedAt().toString());
        data.put("updated_at", view.getUpdatedAt().toString());
        data.put("lines", view.getLines().stream()
                .map(line -> Map.of("order_detail_id", Long.toString(line.getOrderDetailId()),
                        "requested_quantity", line.getRequestedQuantity(), "received_quantity", line.getReceivedQuantity()))
                .collect(Collectors.toList()));
        return data;
    }

    static Map<String, Object> refundHistory(long order, long parcel, BuyerHistory history) {
        return Map.of("order_id", Long.toString(order), "package_id", Long.toString(parcel),
                "truncated", history.isTruncated(), "refund_batches", history.getBatches().stream().map(batch -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("case_id", Long.toString(batch.getCaseId()));
                    row.put("receipt_id", Long.toString(batch.getReceiptId()));
                    row.put("status", batch.getStatus());
                    row.put("refunded_minor", batch.getRefundedMinor() == null ? null
                            : JsonNodeFactory.instance.numberNode(batch.getRefundedMinor().longValue()));
                    return row;
                }).collect(Collectors.toList()));
    }

    private static Map<String, Object> receipt(ReceiptView view) {
        return Map.of("receipt", receiptFields(view));
    }

    private static Map<String, Object> receiptFields(ReceiptView view) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("receipt_id", Long.toString(view.getId()));
        data.put("status", view.getStatus());
        data.put("refunded_minor", view.getRefundedMinor() == null ? null
                : JsonNodeFactory.instance.numberNode(view.getRefundedMinor().longValue()));
        data.put("lines", view.getQuantities().entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(line -> Map.of("order_detail_id", Long.toString(line.getKey()), "received_quantity", line.getValue()))
                .collect(Collectors.toList()));
        return data;
    }

    static ResponseEntity<?> ok(Map<String, Object> data) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(data);
    }

    static ResponseEntity<?> failed(int status, String code) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("reason_code", code));
    }
}
