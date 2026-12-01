package com.hmall.item.inventory;

import com.hmall.common.connector.ConnectorAccessContext;
import com.hmall.common.connector.ConnectorCursorCodec;
import com.hmall.common.connector.GlobalCommitVerifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Instant;
import java.util.*;

/** Read-only connector projection from ZMall source facts. Never accepts a caller-supplied merchant id. */
@Service
public class ConnectorReadService {
    private final JdbcTemplate jdbc;
    private final GlobalCommitVerifier commits;

    public ConnectorReadService(JdbcTemplate jdbc, GlobalCommitVerifier commits) {
        this.jdbc = jdbc;
        this.commits = commits;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Map<String, Object> catalog(ConnectorAccessContext context, String cursor, int limit) {
        requireScope(context, "catalog:read");
        Map<String, Object> response = page("catalog", context, cursor, limit,
                "SELECT id,name,price,image,category,brand,sold,status,description,main_images,detail_images,"
                        + "target_gender,care_instructions,origin,weight,spu_code,category_id,catalog_revision,update_time "
                        + "FROM item WHERE creater=? AND item_type=1 AND status<>3 AND id>? AND id<=? ORDER BY id LIMIT ?",
                "SELECT COALESCE(MAX(id),0) FROM item WHERE creater=? AND item_type=1 AND status<>3",
                row -> {
                    requireCommittedEvents("catalog.product.changed", text(row.get("id")));
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("external_product_id", text(row.get("id")));
                    item.put("name", row.get("name")); item.put("price_minor", row.get("price"));
                    item.put("image", row.get("image")); item.put("category", row.get("category"));
                    item.put("brand", row.get("brand")); item.put("lifetime_sold", row.get("sold"));
                    item.put("status", row.get("status")); item.put("description", row.get("description"));
                    item.put("main_images", row.get("main_images")); item.put("detail_images", row.get("detail_images"));
                    item.put("target_gender", row.get("target_gender")); item.put("care_instructions", row.get("care_instructions"));
                    item.put("origin", row.get("origin")); item.put("weight_grams", row.get("weight"));
                    item.put("external_product_code", row.get("spu_code")); item.put("category_id", row.get("category_id"));
                    item.put("revision", row.get("catalog_revision")); item.put("source_updated_at", row.get("update_time"));
                    item.put("store_id", context.getStoreId());
                    return item;
                });
        attachCatalogSkus(response);
        return response;
    }

    @SuppressWarnings("unchecked")
    private void attachCatalogSkus(Map<String, Object> response) {
        List<Map<String, Object>> products = (List<Map<String, Object>>) response.get("items");
        if (products == null || products.isEmpty()) return;

        List<Long> productIds = products.stream()
                .map(product -> Long.valueOf(String.valueOf(product.get("external_product_id"))))
                .collect(java.util.stream.Collectors.toList());
        String placeholders = String.join(",", Collections.nCopies(productIds.size(), "?"));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id,spu_id,sku_code,name,price,revision,image,spec_json,bar_code,status,update_time "
                        + "FROM sku WHERE spu_id IN (" + placeholders + ") ORDER BY spu_id,id",
                productIds.toArray());
        attachSkuRows(products, rows);
    }

    static void attachSkuRows(List<Map<String, Object>> products, List<Map<String, Object>> rows) {
        Map<Long, List<Map<String, Object>>> byProduct = new HashMap<>();
        for (Map<String, Object> row : rows) {
            long productId = number(row.get("spu_id"));
            byProduct.computeIfAbsent(productId, ignored -> new ArrayList<>()).add(connectorSkuFact(row));
        }
        for (Map<String, Object> product : products) {
            long productId = Long.parseLong(String.valueOf(product.get("external_product_id")));
            product.put("skus", byProduct.getOrDefault(productId, Collections.emptyList()));
        }
    }

    static Map<String, Object> connectorSkuFact(Map<String, Object> row) {
        Map<String, Object> sku = new LinkedHashMap<>();
        sku.put("external_sku_id", text(row.get("id")));
        sku.put("external_product_id", text(row.get("spu_id")));
        sku.put("sku_code", row.get("sku_code"));
        sku.put("name", row.get("name"));
        sku.put("price_minor", row.get("price"));
        sku.put("revision", row.get("revision"));
        sku.put("image", row.get("image"));
        sku.put("specification", row.get("spec_json"));
        sku.put("barcode", row.get("bar_code"));
        sku.put("status", row.get("status"));
        sku.put("source_updated_at", row.get("update_time"));
        return sku;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Map<String, Object> inventory(ConnectorAccessContext context, String cursor, int limit) {
        requireScope(context, "inventory:read");
        return page("inventory", context, cursor, limit,
                "SELECT s.id,s.spu_id,s.sku_code,s.name,s.price,s.stock,s.revision,s.image,s.spec_json,s.bar_code,s.status,s.update_time "
                        + "FROM sku s JOIN item i ON i.id=s.spu_id WHERE i.creater=? AND i.item_type=1 AND i.status<>3 AND s.id>? AND s.id<=? ORDER BY s.id LIMIT ?",
                "SELECT COALESCE(MAX(s.id),0) FROM sku s JOIN item i ON i.id=s.spu_id WHERE i.creater=? AND i.item_type=1 AND i.status<>3",
                row -> inventoryFact(context, row));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Map<String, Object> inventoryBySku(ConnectorAccessContext context, long skuId) {
        requireScope(context, "inventory:read");
        if (skuId <= 0) throw new IllegalArgumentException("Invalid SKU id");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT s.id,s.spu_id,s.sku_code,s.name,s.price,s.stock,s.revision,s.image,s.spec_json,s.bar_code,s.status,s.update_time "
                + "FROM sku s JOIN item i ON i.id=s.spu_id WHERE s.id=? AND i.creater=? AND i.item_type=1 AND i.status<>3",
                skuId, context.getMerchantId());
        if (rows.isEmpty()) throw new NoSuchElementException("SKU not found");
        Map<String, Object> result = inventoryFact(context, rows.get(0));
        result.put("observed_at", Instant.now().toString());
        result.put("complete", true);
        return result;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Map<String, Object> receipts(ConnectorAccessContext context, String cursor, int limit) {
        requireScope(context, "receipts:read");
        return page("receipts", context, cursor, limit,
                "SELECT r.receipt_id,r.operation_id,r.receipt_key,r.created_at,o.global_xid FROM inventory_receipt r "
                        + "JOIN inventory_operation o ON o.id=r.operation_id "
                        + "WHERE r.merchant_id=? AND r.operation_id>? AND r.operation_id<=? ORDER BY r.operation_id LIMIT ?",
                "SELECT COALESCE(MAX(r.operation_id),0) FROM inventory_receipt r WHERE r.merchant_id=?",
                row -> {
                    requireCommittedReceipt((String) row.get("global_xid"));
                    Map<String, Object> receipt = new LinkedHashMap<>();
                    String receiptId = String.valueOf(row.get("receipt_id"));
                    receipt.put("receipt_id", receiptId); receipt.put("source_operation_id", text(row.get("operation_id")));
                    receipt.put("receipt_key", row.get("receipt_key")); receipt.put("received_at", instantText(row.get("created_at")));
                    receipt.put("lines", jdbc.queryForList("SELECT line_id,item_id,sku_id,quantity,inventory_revision FROM inventory_receipt_line WHERE receipt_id=? ORDER BY line_id",
                            receiptId).stream().map(ConnectorReadService::connectorReceiptLine)
                            .collect(java.util.stream.Collectors.toList()));
                    return receipt;
                });
    }

    static Map<String, Object> connectorReceiptLine(Map<String, Object> row) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("line_id", text(row.get("line_id")));
        value.put("external_product_id", text(row.get("item_id")));
        value.put("external_sku_id", text(row.get("sku_id")));
        value.put("quantity", row.get("quantity"));
        value.put("inventory_revision", row.get("inventory_revision"));
        return value;
    }

    static String instantText(Object value) {
        if (value instanceof java.sql.Timestamp) return ((java.sql.Timestamp) value).toInstant().toString();
        if (value instanceof java.util.Date) return ((java.util.Date) value).toInstant().toString();
        if (value instanceof Instant) return ((Instant) value).toString();
        throw new IllegalStateException("Receipt timestamp cannot be represented as an instant");
    }

    private Map<String, Object> inventoryFact(ConnectorAccessContext context, Map<String, Object> row) {
        String skuId = text(row.get("id"));
        requireCommittedEvents("inventory.level.changed", skuId);
        requireCommittedEvents("catalog.product.changed", text(row.get("spu_id")));
        long stock = number(row.get("stock"));
        boolean enabled = number(row.get("status")) == 1;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("external_sku_id", skuId); result.put("external_product_id", text(row.get("spu_id")));
        result.put("sku_code", row.get("sku_code")); result.put("name", row.get("name"));
        result.put("price_minor", row.get("price")); result.put("stock_qty", stock);
        result.put("available_qty", enabled ? stock : 0); result.put("enabled", enabled);
        result.put("revision", row.get("revision")); result.put("image", row.get("image"));
        result.put("specification", row.get("spec_json")); result.put("barcode", row.get("bar_code"));
        result.put("quality", "ready"); result.put("source_updated_at", row.get("update_time"));
        result.put("store_id", context.getStoreId());
        return result;
    }

    private void requireCommittedEvents(String eventType, String resourceId) {
        List<String> unresolved = jdbc.query("SELECT o.global_xid FROM connector_outbox o "
                        + "LEFT JOIN connector_outbox_delivery d ON d.event_id=o.event_id "
                        + "WHERE o.event_type=? AND o.resource_id=? AND o.global_xid IS NOT NULL "
                        + "AND COALESCE(d.commit_proven,FALSE)=FALSE ORDER BY o.created_at DESC LIMIT 101",
                (rs, index) -> rs.getString(1), eventType, resourceId);
        if (unresolved.size() > 100) throw new ConnectorStatePendingException();
        for (String xid : unresolved) requireCommittedXid(xid);
    }

    private void requireCommittedXid(String xid) {
        if (xid != null && commits.status(xid) != GlobalCommitVerifier.CommitState.COMMITTED) {
            throw new ConnectorStatePendingException();
        }
    }

    private void requireCommittedReceipt(String xid) {
        if (xid == null) return; // A visible local transaction is already committed.
        Long proven = jdbc.queryForObject("SELECT COUNT(*) FROM connector_outbox o "
                + "JOIN connector_outbox_delivery d ON d.event_id=o.event_id "
                + "WHERE o.global_xid=? AND o.event_type='inventory.level.changed' AND d.commit_proven=TRUE",
                Long.class, xid);
        if (proven == null || proven == 0) requireCommittedXid(xid);
    }

    private Map<String, Object> page(String resource, ConnectorAccessContext context, String cursor, int limit,
                                     String query, String maxQuery,
                                     java.util.function.Function<Map<String, Object>, Map<String, Object>> mapper) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be 1..100");
        long after = 0, highWater;
        if (cursor == null || cursor.isBlank()) {
            highWater = Objects.requireNonNull(jdbc.queryForObject(maxQuery, Long.class, context.getMerchantId()));
        } else {
            ConnectorCursorCodec.Position position = ConnectorCursorCodec.decode(cursor, resource, context);
            after = position.getAfterId(); highWater = position.getHighWaterId();
        }
        List<Map<String, Object>> rows = jdbc.queryForList(query, context.getMerchantId(), after, highWater, limit + 1);
        boolean more = rows.size() > limit;
        List<Map<String, Object>> items = new ArrayList<>();
        for (int index = 0; index < Math.min(limit, rows.size()); index++) items.add(mapper.apply(rows.get(index)));
        String next = null;
        if (more && !items.isEmpty()) {
            long lastId = number(rows.get(limit - 1).get("id") == null ? rows.get(limit - 1).get("operation_id") : rows.get(limit - 1).get("id"));
            if (lastId < highWater) next = ConnectorCursorCodec.encode(resource, context, lastId, highWater);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("items", items); response.put("next_cursor", next); response.put("watermark", Long.toString(highWater));
        response.put("observed_at", Instant.now().toString()); response.put("complete", !more);
        return response;
    }

    private static void requireScope(ConnectorAccessContext context, String scope) {
        if (context == null || !context.allows(scope)) throw new SecurityException("Connector scope denied");
    }
    private static String text(Object value) { return value == null ? null : String.valueOf(value); }
    private static long number(Object value) {
        if (value instanceof Boolean) return (Boolean) value ? 1L : 0L;
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }
}
