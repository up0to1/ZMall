package com.hmall.trade.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.hmall.api.dto.BuyerReturnCommand;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.service.CheckoutException;
import com.hmall.trade.service.CheckoutRequestStore;
import com.hmall.trade.service.ReturnCaseService;
import com.hmall.trade.service.ReturnReceiptLedger;
import com.hmall.trade.service.StorePackageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/orders/internal/mallwork-buyer-directory")
public class BuyerOrderDirectoryController {
    private static final int PAGE_SIZE = 10;
    private static final int DETAIL_LIMIT = 50;
    private static final int HISTORY_LIMIT = 50;
    private static final String VISIBLE = "SELECT id,status,total_fee,create_time FROM `order` WHERE user_id=? AND user_deleted=0";
    private static final String CHILD_SCOPE = " JOIN `order` parent ON parent.id=child.order_id WHERE parent.user_id=? AND parent.user_deleted=0 AND parent.id=?";
    private final JdbcTemplate jdbc;
    private final CheckoutRequestStore checkouts;
    private final ReturnReceiptLedger receipts;
    private final ReturnCaseService returnCases;

    public BuyerOrderDirectoryController(JdbcTemplate jdbc, CheckoutRequestStore checkouts) {
        this(jdbc, checkouts, null);
    }

    public BuyerOrderDirectoryController(JdbcTemplate jdbc, CheckoutRequestStore checkouts, ReturnReceiptLedger receipts) {
        this(jdbc, checkouts, receipts, null);
    }

    @Autowired
    public BuyerOrderDirectoryController(JdbcTemplate jdbc, CheckoutRequestStore checkouts,
                                         ReturnReceiptLedger receipts, ReturnCaseService returnCases) {
        this.jdbc = jdbc;
        this.checkouts = checkouts;
        this.receipts = receipts;
        this.returnCases = returnCases;
    }

    @PostMapping
    @Transactional(readOnly = true)
    public Map<String, Object> list(@RequestBody JsonNode form) {
        Long buyer = UserContext.getUser();
        if (buyer == null || buyer <= 0) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        if (form.isObject() && form.size() == 1 && form.has("order_id")) return detail(buyer, form.get("order_id"));
        if (form.isObject() && form.size() == 1 && form.has("return_case_id")) return returnDetail(form.get("return_case_id"));
        if (form.isObject() && form.has("return_page")) return returnDirectory(form);
        if (!form.isObject() || form.size() != 2 || !form.path("payable").isBoolean()) throw invalid();
        boolean payable = form.path("payable").booleanValue();
        JsonNode references = form.path("references");
        if (!references.isMissingNode()) return linked(buyer, references, payable);
        JsonNode page = form.path("page");
        if (!page.isInt() || page.intValue() < 1 || page.intValue() > 100000) throw invalid();
        String sql = VISIBLE + (payable ? " AND status=1" : "") + " ORDER BY create_time DESC,id DESC LIMIT ? OFFSET ?";
        List<Map<String, Object>> rows = jdbc.query(sql, BuyerOrderDirectoryController::summary,
                buyer, PAGE_SIZE + 1, (page.intValue() - 1) * PAGE_SIZE);
        return Map.of("orders", rows.subList(0, Math.min(rows.size(), PAGE_SIZE)),
                "has_more", rows.size() > PAGE_SIZE, "uncertain", 0);
    }

    private Map<String, Object> returnDirectory(JsonNode form) {
        if (form.size() != 2 || !form.path("return_page").isInt() || !form.path("status").isTextual()) throw invalid();
        if (returnCases == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        try {
            return returnCases.buyerPage(form.get("return_page").intValue(), form.get("status").textValue());
        } catch (IllegalArgumentException error) {
            throw invalid();
        }
    }

    private Map<String, Object> returnDetail(JsonNode identifier) {
        long caseId;
        try { caseId = BuyerReturnCommand.id(identifier); }
        catch (IllegalArgumentException error) { throw invalid(); }
        if (returnCases == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var detail = returnCases.buyerDetail(caseId);
        if (detail == null) return Collections.singletonMap("return_detail", null);
        var data = new LinkedHashMap<>(ReturnCaseController.refundHistory(
                detail.getOrderId(), detail.getPackageId(), detail.getRefunds()));
        data.put("case_id", Long.toString(detail.getCaseId()));
        data.put("return_case", detail.getReturnCase() == null ? null : ReturnCaseController.returnCase(detail.getReturnCase()));
        return Map.of("return_detail", data);
    }

    private Map<String, Object> detail(long buyer, JsonNode identifier) {
        if (!identifier.isTextual() || !identifier.textValue().matches("[1-9][0-9]{0,18}")) throw invalid();
        long orderId;
        try { orderId = Long.parseLong(identifier.textValue()); }
        catch (NumberFormatException error) { throw invalid(); }
        var orders = jdbc.query("SELECT id,status,total_fee,create_time,pay_time,consign_time FROM `order` WHERE user_id=? AND user_deleted=0 AND id=?",
                (result, row) -> {
                    Map<String, Object> order = summary(result, row);
                    var paid = result.getObject("pay_time", LocalDateTime.class);
                    var shipped = result.getObject("consign_time", LocalDateTime.class);
                    order.put("paid_at", paid == null ? null : paid.toString());
                    order.put("shipped_at", shipped == null ? null : shipped.toString());
                    return order;
                }, buyer, orderId);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("order", null);
        if (orders.isEmpty()) return envelope;
        var lines = jdbc.query("SELECT child.id,child.sku_id,child.name,child.num,child.price FROM order_detail child" + CHILD_SCOPE + " ORDER BY child.id LIMIT ?",
                (result, row) -> {
                    Map<String, Object> line = new LinkedHashMap<>();
                    line.put("line_id", Long.toString(result.getLong("id")));
                    var sku = result.getObject("sku_id", Long.class);
                    line.put("sku_id", sku != null && sku > 0 ? sku.toString() : null);
                    line.put("title", result.getString("name"));
                    line.put("quantity", result.getObject("num", Integer.class));
                    line.put("unit_price_minor", result.getObject("price", Integer.class));
                    return line;
                }, buyer, orderId, DETAIL_LIMIT + 1);
        var packages = jdbc.query("SELECT child.id,child.status,child.paid_amount,child.refunded_amount,child.logistics_company,child.logistics_number FROM order_store_package child"
                        + CHILD_SCOPE + " ORDER BY child.id LIMIT ?",
                (result, row) -> {
                    Map<String, Object> box = shipping(result, row);
                    box.put("package_id", Long.toString(result.getLong("id")));
                    int status = result.getInt("status");
                    box.put("status", status);
                    String action = StorePackageService.buyerAftersalesAction(status);
                    box.put("aftersales_action", action.isEmpty() ? null : action);
                    box.put("paid_minor", result.getObject("paid_amount", Long.class));
                    box.put("refunded_minor", result.getObject("refunded_amount", Long.class));
                    return box;
                }, buyer, orderId, DETAIL_LIMIT + 1);
        var legacyShipping = packages.isEmpty() ? jdbc.query("SELECT child.logistics_company,child.logistics_number FROM order_logistics child" + CHILD_SCOPE,
                BuyerOrderDirectoryController::shipping, buyer, orderId) : List.<Map<String, Object>>of();
        var visiblePackages = packages.subList(0, Math.min(packages.size(), DETAIL_LIMIT));
        if (receipts != null) {
            var parcelIds = new ArrayList<Long>();
            for (var parcel : visiblePackages) parcelIds.add(Long.valueOf((String) parcel.get("package_id")));
            var pending = receipts.pendingBuyerPackages(orderId, buyer, parcelIds);
            for (int index = 0; index < visiblePackages.size(); index++) {
                if (pending.contains(parcelIds.get(index))) {
                    var parcel = visiblePackages.get(index);
                    parcel.put("refund_verification_pending", true);
                    parcel.put("refunded_minor", null);
                    parcel.put("aftersales_action", null);
                }
            }
        }
        var order = orders.get(0);
        order.put("lines", lines.subList(0, Math.min(lines.size(), DETAIL_LIMIT)));
        order.put("packages", visiblePackages);
        order.put("legacy_shipping", legacyShipping.isEmpty() ? null : legacyShipping.get(0));
        order.put("truncated", lines.size() > DETAIL_LIMIT || packages.size() > DETAIL_LIMIT);
        order.put("aftersales_history", aftersalesHistory(buyer, orderId, visiblePackages));
        envelope.put("order", order);
        return envelope;
    }

    private Map<String, Object> aftersalesHistory(long buyer, long orderId, List<Map<String, Object>> packages) {
        if (packages.isEmpty()) return Map.of("events", List.of(), "disputes", List.of(), "truncated", false);
        String scope = " JOIN order_store_package child ON child.id=history.package_id" + CHILD_SCOPE
                + " AND child.id IN (" + String.join(",", Collections.nCopies(packages.size(), "?")) + ")";
        var arguments = new ArrayList<Object>();
        arguments.add(buyer);
        arguments.add(orderId);
        for (var parcel : packages) arguments.add(Long.valueOf((String) parcel.get("package_id")));
        arguments.add(HISTORY_LIMIT + 1);
        var events = jdbc.query("SELECT history.package_id,history.action,history.created_at FROM order_package_event history" + scope
                        + " AND history.action IN ('ship','transit','out-for-delivery','delivered','delivery-exception','confirm',"
                        + "'return','cancel-return','reject-return','refund','approve-return','dispute-open','dispute-close')"
                        + " ORDER BY history.id DESC LIMIT ?",
                (result, row) -> Map.of("package_id", Long.toString(result.getLong("package_id")),
                        "action", result.getString("action"),
                        "created_at", result.getObject("created_at", LocalDateTime.class).toString()),
                arguments.toArray());
        var disputes = jdbc.query("SELECT history.package_id,history.kind,history.status FROM order_dispute history" + scope
                        + " AND history.buyer_id=parent.user_id AND history.kind IN ('delivery','aftersales')"
                        + " AND history.status IN ('OPEN','CLOSED') ORDER BY history.id DESC LIMIT ?",
                (result, row) -> Map.of("package_id", Long.toString(result.getLong("package_id")),
                        "kind", result.getString("kind"), "status", result.getString("status")),
                arguments.toArray());
        return Map.of("events", events.subList(0, Math.min(events.size(), HISTORY_LIMIT)),
                "disputes", disputes.subList(0, Math.min(disputes.size(), HISTORY_LIMIT)),
                "truncated", events.size() > HISTORY_LIMIT || disputes.size() > HISTORY_LIMIT);
    }

    private static Map<String, Object> shipping(java.sql.ResultSet result, int row) throws java.sql.SQLException {
        Map<String, Object> leg = new LinkedHashMap<>();
        leg.put("carrier", result.getString("logistics_company"));
        leg.put("tracking", result.getString("logistics_number"));
        return leg;
    }

    private Map<String, Object> linked(long buyer, JsonNode references, boolean payable) {
        if (!references.isArray() || references.size() > PAGE_SIZE) throw invalid();
        var keys = new HashSet<String>();
        for (JsonNode reference : references) {
            if (!reference.isTextual() || !reference.textValue().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    || !keys.add(reference.textValue())) throw invalid();
        }
        var rows = new ArrayList<Map<String, Object>>();
        var seen = new HashSet<Long>();
        int uncertain = 0;
        String sql = VISIBLE + " AND id=?" + (payable ? " AND status=1" : "");
        for (JsonNode reference : references) {
            Long orderId;
            try {
                orderId = checkouts.committedBuyerOrder(buyer, reference.textValue());
            } catch (CheckoutException unresolved) {
                if (!"CHECKOUT_UNCONFIRMED".equals(unresolved.getErrorCode())) throw unresolved;
                uncertain++;
                continue;
            }
            if (seen.add(orderId)) rows.addAll(jdbc.query(sql, BuyerOrderDirectoryController::summary, buyer, orderId));
        }
        return Map.of("orders", rows, "has_more", false, "uncertain", uncertain);
    }

    private static Map<String, Object> summary(java.sql.ResultSet result, int row) throws java.sql.SQLException {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("order_id", Long.toString(result.getLong("id")));
        value.put("status", result.getObject("status", Integer.class));
        value.put("payable_minor", result.getObject("total_fee", Integer.class));
        var created = result.getObject("create_time", LocalDateTime.class);
        value.put("created_at", created == null ? null : created.toString());
        return value;
    }

    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "无效订单查询范围");
    }
}
