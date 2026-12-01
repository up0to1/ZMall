package com.hmall.item.replenishment;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.client.ReplenishmentTradeClient;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** ZMall-authoritative policy, recommendation and purchase ledger operations. */
@Service
public class MerchantReplenishmentService {
    private static final int SALES_WINDOW_DAYS = 30;
    private final Map<String, ReplenishmentSnapshot> replenishmentSnapshots = new LinkedHashMap<>();

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public Map<String, Object> overviewPage(long merchantId, long actorId, String clientId,
            String cursor, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid replenishment page size");
        String snapshotId;
        int offset;
        ReplenishmentSnapshot snapshot;
        if (cursor == null) {
            Map<String, Object> overview = overview(merchantId);
            Object rawItems = overview.get("items");
            if (!(rawItems instanceof List<?>) || ((List<?>) rawItems).size() > 10000) {
                throw new IllegalStateException("Replenishment snapshot item limit exceeded");
            }
            String encoded = encode(overview);
            int bytes = encoded.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > 16 * 1024 * 1024) {
                throw new IllegalStateException("Replenishment snapshot byte limit exceeded");
            }
            snapshotId = UUID.randomUUID().toString();
            snapshot = new ReplenishmentSnapshot(merchantId, actorId, clientId, limit,
                    encoded, hash(encoded), bytes, System.nanoTime());
            if (((List<?>) rawItems).size() > limit) {
                synchronized (replenishmentSnapshots) {
                    long now = System.nanoTime();
                    replenishmentSnapshots.values().removeIf(value -> now - value.createdNanos >= 60_000_000_000L);
                    long retainedBytes = 0;
                    long storeBytes = 0;
                    int storeCount = 0;
                    int scopeCount = 0;
                    for (ReplenishmentSnapshot retained : replenishmentSnapshots.values()) {
                        retainedBytes += retained.bytes;
                        if (retained.merchantId == merchantId) {
                            storeCount++;
                            storeBytes += retained.bytes;
                            if (retained.actorId == actorId && java.util.Objects.equals(retained.clientId, clientId)) {
                                scopeCount++;
                            }
                        }
                    }
                    if (scopeCount >= 2 || storeCount >= 4 || storeBytes + bytes > 16 * 1024 * 1024) {
                        throw new IllegalStateException("Replenishment snapshot scope capacity exceeded");
                    }
                    if (replenishmentSnapshots.size() >= 32) {
                        throw new IllegalStateException("Replenishment snapshot capacity exceeded");
                    }
                    if (retainedBytes + bytes > 32 * 1024 * 1024) {
                        throw new IllegalStateException("Replenishment snapshot byte limit exceeded");
                    }
                    replenishmentSnapshots.put(snapshotId, snapshot);
                }
            }
            offset = 0;
        } else {
            if (!cursor.matches("[a-f0-9-]{36}:[1-9][0-9]{0,4}")) {
                throw new IllegalArgumentException("Invalid replenishment cursor");
            }
            int separator = cursor.indexOf(':');
            snapshotId = cursor.substring(0, separator);
            offset = Integer.parseInt(cursor.substring(separator + 1));
            synchronized (replenishmentSnapshots) {
                long now = System.nanoTime();
                replenishmentSnapshots.values().removeIf(value -> now - value.createdNanos >= 60_000_000_000L);
                snapshot = replenishmentSnapshots.get(snapshotId);
                if (snapshot == null || snapshot.merchantId != merchantId || snapshot.actorId != actorId
                        || !java.util.Objects.equals(snapshot.clientId, clientId) || snapshot.limit != limit) {
                    throw new IllegalStateException("Replenishment snapshot expired or binding changed");
                }
            }
        }
        Map<String, Object> frozen;
        try {
            frozen = json.readValue(snapshot.encoded, Map.class);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Replenishment snapshot decoding failed", error);
        }
        List<?> items = (List<?>) frozen.get("items");
        if (offset > 0 && (offset >= items.size() || offset % limit != 0)) {
            throw new IllegalArgumentException("Invalid replenishment cursor offset");
        }
        int end = Math.min(offset + limit, items.size());
        Map<String, Object> result = new LinkedHashMap<>(frozen);
        result.put("items", new ArrayList<>(items.subList(offset, end)));
        result.put("snapshot_id", snapshotId);
        result.put("snapshot_version", snapshot.version);
        result.put("total_count", items.size());
        result.put("next_cursor", end < items.size() ? snapshotId + ":" + end : null);
        result.put("complete", end == items.size());
        return result;
    }

    private static final class ReplenishmentSnapshot {
        private final long merchantId;
        private final long actorId;
        private final String clientId;
        private final int limit;
        private final String encoded;
        private final String version;
        private final int bytes;
        private final long createdNanos;

        private ReplenishmentSnapshot(long merchantId, long actorId, String clientId, int limit,
                String encoded, String version, int bytes, long createdNanos) {
            this.merchantId = merchantId;
            this.actorId = actorId;
            this.clientId = clientId;
            this.limit = limit;
            this.encoded = encoded;
            this.version = version;
            this.bytes = bytes;
            this.createdNanos = createdNanos;
        }
    }
    private final JdbcTemplate jdbc;
    private final ReplenishmentTradeClient trade;
    private final ObjectMapper json;

    public MerchantReplenishmentService(JdbcTemplate jdbc, ReplenishmentTradeClient trade, ObjectMapper json) {
        this.jdbc = jdbc;
        this.trade = trade;
        this.json = json;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> overview(long merchantId) {
        Map<String, Object> salesResponse = trade.querySkuSales(merchantId, SALES_WINDOW_DAYS);
        Map<String, Map<String, Object>> salesBySku = new LinkedHashMap<>();
        Object rawSales = salesResponse.get("items");
        if (rawSales instanceof List<?>) {
            for (Object raw : (List<?>) rawSales) {
                if (raw instanceof Map<?, ?>) {
                    Map<?, ?> row = (Map<?, ?>) raw;
                    Object skuId = row.get("sku_id");
                    if (skuId != null) salesBySku.put(String.valueOf(skuId), stringKeyed(row));
                }
            }
        }
        String salesQuality = String.valueOf(salesResponse.getOrDefault("quality", "unknown"));
        Map<Long, Map<String, Object>> policies = loadPolicies(merchantId);
        List<Map<String, Object>> skus = jdbc.queryForList(
                "SELECT i.id item_id,i.name product_name,i.status product_status,s.id sku_id,"
                        + "s.name sku_name,s.price,s.stock,s.revision inventory_revision,s.status sku_status,s.spec_json "
                        + "FROM item i JOIN sku s ON s.spu_id=i.id "
                        + "WHERE i.creater=? AND i.item_type=1 AND i.status<>3 AND s.status<>3 ORDER BY i.id,s.id",
                merchantId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> sku : skus) {
            long skuId = number(sku.get("sku_id"));
            Map<String, Object> policy = effectivePolicy(policies.get(0L), policies.get(skuId));
            Map<String, Object> sale = salesBySku.getOrDefault(Long.toString(skuId), Map.of());
            long sold30 = number(sale.get("net_paid_quantity"));
            long stock = number(sku.get("stock"));
            long inTransit = number(jdbc.queryForObject(
                    "SELECT COALESCE(SUM(l.ordered_qty-l.received_qty-l.cancelled_qty),0) "
                            + "FROM merchant_purchase_order_lines l JOIN merchant_purchase_orders p "
                            + "ON p.purchase_id=l.purchase_id AND p.merchant_id=l.merchant_id "
                            + "WHERE l.merchant_id=? AND l.sku_id=? AND p.status NOT IN ('CANCELLED','RECEIVED')",
                    Long.class, merchantId, skuId));
            List<String> blocked = new ArrayList<>();
            if (policy == null || policy.get("safety_stock_qty") == null
                    || policy.get("lead_time_days") == null || policy.get("target_coverage_days") == null) {
                blocked.add("missing_policy");
            }
            if (!"complete".equals(salesQuality)) blocked.add("sales_history_incomplete");
            long recommended = 0;
            if (blocked.isEmpty()) {
                long lead = number(policy.get("lead_time_days"));
                long coverage = number(policy.get("target_coverage_days"));
                long safety = number(policy.get("safety_stock_qty"));
                long demandQty = (long) Math.ceil(sold30 * (lead + coverage) / (double) SALES_WINDOW_DAYS);
                recommended = Math.max(0L, Math.addExact(safety, demandQty) - stock - inTransit);
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("item_id", sku.get("item_id"));
            row.put("product_name", sku.get("product_name"));
            row.put("sku_id", Long.toString(skuId));
            row.put("sku_name", sku.get("sku_name"));
            row.put("specification", sku.get("spec_json"));
            row.put("stock_qty", stock);
            row.put("inventory_revision", sku.get("inventory_revision"));
            row.put("sales_30d_qty", sold30);
            row.put("sales_quality", salesQuality);
            row.put("in_transit_qty", inTransit);
            row.put("policy", policy);
            row.put("recommended_qty", recommended);
            row.put("blocked_reasons", blocked);
            items.add(row);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("merchant_id", merchantId);
        result.put("window_days", SALES_WINDOW_DAYS);
        result.put("observed_at", salesResponse.get("observed_at"));
        result.put("sales_quality", salesQuality);
        result.put("default_policy", policies.get(0L));
        result.put("items", items);
        return result;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> receipts(long merchantId) {
        return jdbc.queryForList(
                "SELECT r.receipt_id,r.receipt_key,r.created_at,l.line_id receipt_line_id,l.item_id,l.sku_id,"
                        + "l.quantity,l.inventory_revision,"
                        + "COALESCE((SELECT SUM(a.quantity) FROM merchant_purchase_receipt_allocations a "
                        + "WHERE a.merchant_id=r.merchant_id AND a.receipt_line_id=l.line_id),0) allocated_qty "
                        + "FROM inventory_receipt r JOIN inventory_operation o ON o.id=r.operation_id "
                        + "JOIN inventory_receipt_line l ON l.receipt_id=r.receipt_id "
                        + "WHERE r.merchant_id=? AND o.status='SUCCEEDED' "
                        + "ORDER BY r.created_at DESC,l.line_id LIMIT 500",
                merchantId);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> purchases(long merchantId) {
        return jdbc.queryForList(
                "SELECT p.purchase_id,p.status,p.revision,p.created_at,p.updated_at,l.purchase_line_id,"
                        + "l.item_id,l.sku_id,l.ordered_qty,l.received_qty,l.cancelled_qty,"
                        + "(l.ordered_qty-l.received_qty-l.cancelled_qty) remaining_qty,l.eta_at,l.revision line_revision "
                        + "FROM merchant_purchase_orders p JOIN merchant_purchase_order_lines l "
                        + "ON l.purchase_id=p.purchase_id AND l.merchant_id=p.merchant_id "
                        + "WHERE p.merchant_id=? ORDER BY p.created_at DESC,l.sku_id",
                merchantId);
    }

    @Transactional
    public Map<String, Object> setPolicy(long merchantId, long actorUserId, long skuScopeId,
                                         Integer safetyStockQty, Integer leadTimeDays,
                                         Integer targetCoverageDays, long expectedRevision, String operationKey) {
        if (skuScopeId < 0 || safetyStockQty != null && safetyStockQty < 0
                || leadTimeDays != null && leadTimeDays < 0
                || targetCoverageDays != null && targetCoverageDays <= 0
                || safetyStockQty == null && leadTimeDays == null && targetCoverageDays == null) {
            throw new IllegalArgumentException("补货策略参数无效");
        }
        if (skuScopeId > 0) requireOwnedSku(merchantId, skuScopeId);
        Map<String, Object> payload = new TreeMap<>();
        payload.put("sku_scope_id", skuScopeId);
        payload.put("safety_stock_qty", safetyStockQty);
        payload.put("lead_time_days", leadTimeDays);
        payload.put("target_coverage_days", targetCoverageDays);
        payload.put("expected_revision", expectedRevision);
        Operation operation = beginOperation(merchantId, actorUserId, "POLICY_SET", operationKey, payload);
        if (operation.duplicate) return operation.result;
        long revision = currentPolicyRevision(merchantId, skuScopeId);
        if (revision != expectedRevision) throw new IllegalStateException("补货策略版本已变化，请刷新后重试");
        revision++;
        try {
            jdbc.update("INSERT INTO merchant_replenishment_policy_versions("
                            + "merchant_id,sku_scope_id,revision,safety_stock_qty,lead_time_days,target_coverage_days,"
                            + "confirmed_by_user_id,request_origin,source_client_id,operation_key) "
                            + "VALUES(?,?,?,?,?,?,?,?,?,?)",
                    merchantId, skuScopeId, revision, safetyStockQty, leadTimeDays, targetCoverageDays,
                    actorUserId, "MERCHANT_UI", null, operationKey);
        } catch (DuplicateKeyException concurrentUpdate) {
            throw new IllegalStateException("补货策略版本已变化，请刷新后重试", concurrentUpdate);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sku_scope_id", skuScopeId);
        result.put("revision", revision);
        result.put("safety_stock_qty", safetyStockQty);
        result.put("lead_time_days", leadTimeDays);
        result.put("target_coverage_days", targetCoverageDays);
        finishOperation(operation, result);
        return result;
    }

    @Transactional
    public Map<String, Object> registerPurchase(long merchantId, long actorUserId, long skuId,
                                                 int orderedQty, LocalDateTime etaAt, String operationKey) {
        return registerPurchase(merchantId, actorUserId, skuId, orderedQty, etaAt, operationKey, null, null, null);
    }

    @Transactional
    public Map<String, Object> registerPurchase(long merchantId, long actorUserId, long skuId,
                                                int orderedQty, LocalDateTime etaAt, String operationKey,
                                                String sourceClientId, String confirmationId, String confirmationHash) {
        if (orderedQty <= 0 || etaAt == null || !etaAt.isAfter(LocalDateTime.now(ZoneId.of("Asia/Shanghai")))) {
            throw new IllegalArgumentException("采购数量或预计到货时间无效");
        }
        long itemId = requireOwnedSku(merchantId, skuId);
        Map<String, Object> payload = new TreeMap<>();
        payload.put("sku_id", skuId);
        payload.put("ordered_qty", orderedQty);
        payload.put("eta_at", etaAt.toString());
        Operation operation = beginOperation(merchantId, actorUserId, "PURCHASE_REGISTER", operationKey, payload, sourceClientId, confirmationId, confirmationHash);
        if (operation.duplicate) return operation.result;
        String purchaseId = UUID.randomUUID().toString();
        String lineId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO merchant_purchase_orders(purchase_id,merchant_id,status,revision,source_operation_id,created_by_user_id) "
                        + "VALUES(?,?,'REGISTERED',1,?,?)",
                purchaseId, merchantId, operation.operationId, actorUserId);
        jdbc.update("INSERT INTO merchant_purchase_order_lines(purchase_line_id,purchase_id,merchant_id,item_id,sku_id,"
                        + "ordered_qty,received_qty,cancelled_qty,eta_at,revision) VALUES(?,?,?,?,?,?,0,0,?,1)",
                lineId, purchaseId, merchantId, itemId, skuId, orderedQty, Timestamp.valueOf(etaAt));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("purchase_id", purchaseId);
        result.put("purchase_line_id", lineId);
        result.put("sku_id", skuId);
        result.put("ordered_qty", orderedQty);
        result.put("status", "REGISTERED");
        finishOperation(operation, result);
        return result;
    }

    @Transactional
    public Map<String, Object> cancelPurchase(long merchantId, long actorUserId, String purchaseId,
                                               long expectedRevision, String operationKey) {
        return cancelPurchase(merchantId, actorUserId, purchaseId, expectedRevision, operationKey, null, null, null);
    }

    @Transactional
    public Map<String, Object> cancelPurchase(long merchantId, long actorUserId, String purchaseId,
                                             long expectedRevision, String operationKey, String sourceClientId,
                                             String confirmationId, String confirmationHash) {
        Map<String, Object> payload = new TreeMap<>();
        payload.put("purchase_id", purchaseId);
        payload.put("expected_revision", expectedRevision);
        Operation operation = beginOperation(merchantId, actorUserId, "PURCHASE_CANCEL", operationKey, payload, sourceClientId, confirmationId, confirmationHash);
        if (operation.duplicate) return operation.result;
        Map<String, Object> purchase = one(
                "SELECT status,revision FROM merchant_purchase_orders WHERE merchant_id=? AND purchase_id=? FOR UPDATE",
                merchantId, purchaseId);
        if (purchase == null || number(purchase.get("revision")) != expectedRevision
                || "RECEIVED".equals(purchase.get("status")) || "CANCELLED".equals(purchase.get("status"))) {
            throw new IllegalStateException("采购单不存在、版本已变化或无法取消");
        }
        jdbc.update("UPDATE merchant_purchase_order_lines SET cancelled_qty=ordered_qty-received_qty,revision=revision+1 "
                        + "WHERE merchant_id=? AND purchase_id=?",
                merchantId, purchaseId);
        jdbc.update("UPDATE merchant_purchase_orders SET status='CANCELLED',revision=revision+1 "
                        + "WHERE merchant_id=? AND purchase_id=?",
                merchantId, purchaseId);
        Map<String, Object> result = Map.of("purchase_id", purchaseId, "status", "CANCELLED");
        finishOperation(operation, result);
        return result;
    }

    @Transactional
    public Map<String, Object> allocateReceipt(long merchantId, long actorUserId, String purchaseId,
                                                String purchaseLineId, String receiptLineId, int quantity,
                                                long expectedPurchaseRevision, String operationKey) {
        return allocateReceipt(merchantId, actorUserId, purchaseId, purchaseLineId, receiptLineId,
                quantity, expectedPurchaseRevision, operationKey, null, null, null);
    }

    @Transactional
    public Map<String, Object> allocateReceipt(long merchantId, long actorUserId, String purchaseId,
                                               String purchaseLineId, String receiptLineId, int quantity,
                                               long expectedPurchaseRevision, String operationKey, String sourceClientId,
                                               String confirmationId, String confirmationHash) {
        if (quantity <= 0) throw new IllegalArgumentException("收货分配数量必须大于零");
        Map<String, Object> payload = new TreeMap<>();
        payload.put("purchase_id", purchaseId);
        payload.put("purchase_line_id", purchaseLineId);
        payload.put("receipt_line_id", receiptLineId);
        payload.put("quantity", quantity);
        payload.put("expected_purchase_revision", expectedPurchaseRevision);
        Operation operation = beginOperation(merchantId, actorUserId, "RECEIPT_ALLOCATE", operationKey, payload, sourceClientId, confirmationId, confirmationHash);
        if (operation.duplicate) return operation.result;
        Map<String, Object> order = one(
                "SELECT p.status,p.revision,l.item_id,l.sku_id,l.ordered_qty,l.received_qty,l.cancelled_qty "
                        + "FROM merchant_purchase_orders p JOIN merchant_purchase_order_lines l "
                        + "ON l.purchase_id=p.purchase_id AND l.merchant_id=p.merchant_id "
                        + "WHERE p.merchant_id=? AND p.purchase_id=? AND l.purchase_line_id=? FOR UPDATE",
                merchantId, purchaseId, purchaseLineId);
        Map<String, Object> receipt = one(
                "SELECT l.item_id,l.sku_id,l.quantity FROM inventory_receipt_line l "
                        + "JOIN inventory_receipt r ON r.receipt_id=l.receipt_id "
                        + "JOIN inventory_operation o ON o.id=r.operation_id "
                        + "WHERE r.merchant_id=? AND l.line_id=? AND o.status='SUCCEEDED' FOR UPDATE",
                merchantId, receiptLineId);
        if (order == null || receipt == null || number(order.get("revision")) != expectedPurchaseRevision
                || number(order.get("sku_id")) != number(receipt.get("sku_id"))
                || number(order.get("item_id")) != number(receipt.get("item_id"))) {
            throw new IllegalStateException("收货明细与采购规格或版本不匹配");
        }
        long alreadyAllocated = number(jdbc.queryForObject(
                "SELECT COALESCE(SUM(quantity),0) FROM merchant_purchase_receipt_allocations "
                        + "WHERE merchant_id=? AND receipt_line_id=?",
                Long.class, merchantId, receiptLineId));
        long remainingReceipt = number(receipt.get("quantity")) - alreadyAllocated;
        long remainingOrder = number(order.get("ordered_qty")) - number(order.get("received_qty"))
                - number(order.get("cancelled_qty"));
        if (quantity > remainingReceipt || quantity > remainingOrder) {
            throw new IllegalStateException("收货数量超过采购或收货单剩余数量");
        }
        Map<String, Object> existing = one("SELECT allocation_id FROM merchant_purchase_receipt_allocations "
                + "WHERE merchant_id=? AND purchase_line_id=? AND receipt_line_id=? FOR UPDATE",
                merchantId, purchaseLineId, receiptLineId);
        String allocationId = existing == null ? UUID.randomUUID().toString() : String.valueOf(existing.get("allocation_id"));
        if (existing == null) {
            jdbc.update("INSERT INTO merchant_purchase_receipt_allocations("
                        + "allocation_id,purchase_id,purchase_line_id,receipt_line_id,inventory_operation_key,"
                        + "merchant_id,sku_id,quantity,actor_user_id) VALUES(?,?,?,?,?,?,?,?,?)",
                allocationId, purchaseId, purchaseLineId, receiptLineId, operationKey,
                    merchantId, number(order.get("sku_id")), quantity, actorUserId);
        } else {
            jdbc.update("UPDATE merchant_purchase_receipt_allocations SET quantity=quantity+? "
                    + "WHERE merchant_id=? AND allocation_id=?", quantity, merchantId, allocationId);
        }
        jdbc.update("UPDATE merchant_purchase_order_lines SET received_qty=received_qty+?,revision=revision+1 "
                        + "WHERE merchant_id=? AND purchase_line_id=?",
                quantity, merchantId, purchaseLineId);
        long open = number(jdbc.queryForObject(
                "SELECT COALESCE(SUM(ordered_qty-received_qty-cancelled_qty),0) "
                        + "FROM merchant_purchase_order_lines WHERE merchant_id=? AND purchase_id=?",
                Long.class, merchantId, purchaseId));
        long received = number(jdbc.queryForObject(
                "SELECT COALESCE(SUM(received_qty),0) FROM merchant_purchase_order_lines "
                        + "WHERE merchant_id=? AND purchase_id=?",
                Long.class, merchantId, purchaseId));
        String status = open == 0 ? "RECEIVED" : received > 0 ? "PARTIALLY_RECEIVED" : "IN_TRANSIT";
        jdbc.update("UPDATE merchant_purchase_orders SET status=?,revision=revision+1 "
                        + "WHERE merchant_id=? AND purchase_id=?",
                status, merchantId, purchaseId);
        Map<String, Object> result = Map.of("allocation_id", allocationId, "purchase_id", purchaseId,
                "receipt_line_id", receiptLineId, "quantity", quantity, "status", status);
        finishOperation(operation, result);
        return result;
    }

    private Map<String, Object> effectivePolicy(Map<String, Object> defaults, Map<String, Object> override) {
        if (defaults == null && override == null) return null;
        Map<String, Object> result = new LinkedHashMap<>();
        if (defaults != null) result.putAll(defaults);
        if (override != null) {
            for (String field : List.of("safety_stock_qty", "lead_time_days", "target_coverage_days")) {
                if (override.get(field) != null) result.put(field, override.get(field));
            }
            result.put("sku_scope_id", override.get("sku_scope_id"));
            result.put("revision", override.get("revision"));
        }
        return result;
    }

    private Map<Long, Map<String, Object>> loadPolicies(long merchantId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT sku_scope_id,revision,safety_stock_qty,lead_time_days,target_coverage_days "
                        + "FROM merchant_replenishment_policy_versions WHERE merchant_id=? "
                        + "ORDER BY revision DESC,policy_version_id DESC",
                merchantId);
        Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            long scope = number(row.get("sku_scope_id"));
            if (!result.containsKey(scope)) result.put(scope, row);
        }
        return result;
    }

    private long currentPolicyRevision(long merchantId, long skuScopeId) {
        Long revision = jdbc.queryForObject(
                "SELECT COALESCE(MAX(revision),0) FROM merchant_replenishment_policy_versions "
                        + "WHERE merchant_id=? AND sku_scope_id=?",
                Long.class, merchantId, skuScopeId);
        return revision == null ? 0 : revision;
    }

    private long requireOwnedSku(long merchantId, long skuId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT i.id item_id FROM sku s JOIN item i ON i.id=s.spu_id "
                        + "WHERE s.id=? AND i.creater=? AND i.item_type=1 AND i.status<>3 AND s.status<>3",
                skuId, merchantId);
        if (rows.size() != 1) throw new IllegalArgumentException("SKU 不属于当前商家或不可用");
        return number(rows.get(0).get("item_id"));
    }

    private Operation beginOperation(long merchantId, long actorId, String type, String key,
                                     Map<String, Object> payload) {
        return beginOperation(merchantId, actorId, type, key, payload, null, null, null);
    }

    private Operation beginOperation(long merchantId, long actorId, String type, String key,
                                     Map<String, Object> payload, String sourceClientId,
                                     String confirmationId, String confirmationHash) {
        if (key == null || !key.matches("[A-Za-z0-9:_./-]{1,128}")) {
            throw new IllegalArgumentException("需要有效幂等键");
        }
        String payloadHash = hash(encode(payload));
        String proposedId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO merchant_replenishment_operations("
                        + "operation_id,merchant_id,operation_key,operation_type,payload_hash,status,actor_user_id,"
                        + "request_origin,source_client_id,confirmation_id,confirmation_hash) "
                        + "VALUES(?,?,?,?,?,'PENDING',?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE payload_hash=payload_hash",
                proposedId, merchantId, key, type, payloadHash, actorId,
                sourceClientId == null ? "MERCHANT_UI" : "MALLWORK_AGENT", sourceClientId, confirmationId, confirmationHash);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT operation_id,payload_hash,status,result_json,actor_user_id,source_client_id,request_origin,confirmation_id,confirmation_hash "
                        + "FROM merchant_replenishment_operations "
                        + "WHERE merchant_id=? AND operation_type=? AND operation_key=? FOR UPDATE",
                merchantId, type, key);
        if (rows.size() != 1) throw new IllegalStateException("幂等操作账本不一致");
        Map<String, Object> row = rows.get(0);
        if (!payloadHash.equals(row.get("payload_hash"))) throw new IllegalStateException("幂等键已用于不同请求");
        if (number(row.get("actor_user_id")) != actorId) throw new IllegalStateException("操作人身份与原请求不匹配");
        if (!java.util.Objects.equals(sourceClientId, row.get("source_client_id"))
                || !java.util.Objects.equals(confirmationId, row.get("confirmation_id"))
                || !java.util.Objects.equals(confirmationHash, row.get("confirmation_hash"))
                || !(sourceClientId == null ? "MERCHANT_UI" : "MALLWORK_AGENT").equals(row.get("request_origin"))) {
            throw new IllegalStateException("操作来源与原请求不匹配");
        }
        String operationId = String.valueOf(row.get("operation_id"));
        if (!proposedId.equals(operationId)) {
            if (!"SUCCEEDED".equals(row.get("status"))) throw new IllegalStateException("操作仍未完成");
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> result = json.readValue(String.valueOf(row.get("result_json")), Map.class);
                return new Operation(operationId, true, result);
            } catch (JsonProcessingException error) {
                throw new IllegalStateException("幂等操作结果损坏", error);
            }
        }
        return new Operation(operationId, false, null);
    }
    private void finishOperation(Operation operation, Map<String, Object> result) {
        jdbc.update("UPDATE merchant_replenishment_operations SET status='SUCCEEDED',result_json=? WHERE operation_id=?",
                encode(result), operation.operationId);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("无法记录补货业务结果", error);
        }
    }

    private String hash(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder();
            for (byte item : bytes) result.append(String.format("%02x", item & 0xff));
            return result.toString();
        } catch (Exception error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }

    private Map<String, Object> one(String sql, Object... args) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static Map<String, Object> stringKeyed(Map<?, ?> input) {
        Map<String, Object> result = new LinkedHashMap<>();
        input.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static long number(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    private static final class Operation {
        private final String operationId;
        private final boolean duplicate;
        private final Map<String, Object> result;
        private Operation(String operationId, boolean duplicate, Map<String, Object> result) {
            this.operationId = operationId;
            this.duplicate = duplicate;
            this.result = result;
        }
    }
}
