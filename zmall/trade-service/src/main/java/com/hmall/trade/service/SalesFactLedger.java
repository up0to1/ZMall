package com.hmall.trade.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.seata.core.context.RootContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/** Durable, attributable paid-sale and reversal facts. Historical rows are never inferred or backfilled. */
@Service
public class SalesFactLedger {
    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();

    public SalesFactLedger(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public int recordPayment(long orderId) {
        requireTransaction();
        List<Map<String, Object>> orders = jdbc.queryForList("SELECT order_type,pay_time FROM `order` WHERE id=?", orderId);
        if (orders.size() != 1 || number(orders.get(0).get("order_type")) != 1 || orders.get(0).get("pay_time") == null) return 0;
        List<Map<String, Object>> snapshots = jdbc.queryForList("SELECT deduct_payload FROM sku_order_inventory WHERE order_id=?", orderId);
        if (snapshots.size() != 1) return 0;
        Map<String, Long> mapped = snapshotLines(String.valueOf(snapshots.get(0).get("deduct_payload")));
        Timestamp paidAt = Timestamp.valueOf(localDateTime(orders.get(0).get("pay_time")));
        String xid = RootContext.getXID(); int inserted = 0;
        List<Map<String, Object>> lines = jdbc.queryForList("SELECT id,item_id,sku_id,num,merchant_id FROM order_detail WHERE order_id=? ORDER BY id", orderId);
        for (Map<String, Object> line : lines) {
            if (line.get("sku_id") == null || line.get("merchant_id") == null) continue;
            long itemId = number(line.get("item_id")), skuId = number(line.get("sku_id"));
            long quantity = number(line.get("num")), merchantId = number(line.get("merchant_id"));
            String identity = itemId + ":" + skuId;
            if (quantity <= 0 || mapped.getOrDefault(identity, -1L) != quantity) continue;
            long detailId = number(line.get("id")); String source = "pay:line:" + detailId;
            int changed = jdbc.update("INSERT IGNORE INTO sales_line_fact(order_id,order_detail_id,source_fact_ref,merchant_id,item_id,sku_id,paid_quantity,paid_at,global_xid) "
                            + "VALUES(?,?,?,?,?,?,?,?,?)", orderId, detailId, source, merchantId, itemId, skuId, quantity, paidAt, xid);
            if (changed == 1) {
                LocalDate day = paidAt.toLocalDateTime().toLocalDate();
                jdbc.update("INSERT INTO sales_daily_aggregate(merchant_id,item_id,sku_id,sales_day,paid_quantity,reversed_quantity,revision) "
                                + "VALUES(?,?,?,?,?,0,1) ON DUPLICATE KEY UPDATE paid_quantity=paid_quantity+VALUES(paid_quantity),revision=revision+1",
                        merchantId, itemId, skuId, day, quantity);
                inserted++;
            }
        }
        return inserted;
    }

    public int reverseOrder(long orderId, String sourceType, String sourceRef) {
        requireTransaction();
        if (!Arrays.asList("UNSHIPPED_REFUND", "UNPAID_CANCEL").contains(sourceType) || blank(sourceRef)) {
            throw new IllegalArgumentException("Invalid sales reversal source");
        }
        List<Map<String, Object>> facts = jdbc.queryForList("SELECT id,order_detail_id,merchant_id,item_id,sku_id,paid_quantity,paid_at "
                + "FROM sales_line_fact WHERE order_id=? ORDER BY order_detail_id FOR UPDATE", orderId);
        int inserted = 0;
        for (Map<String, Object> fact : facts) {
            inserted += addReversal(fact, sourceType, sourceRef, number(fact.get("paid_quantity")), "task:" + sourceRef + ":line:" + fact.get("order_detail_id"));
        }
        return inserted;
    }

    public int reversePackage(long orderId,long merchantId,long packageId) {
        requireTransaction();
        List<Map<String,Object>> facts=jdbc.queryForList("SELECT id,order_detail_id,merchant_id,item_id,sku_id,paid_quantity,paid_at FROM sales_line_fact WHERE order_id=? AND merchant_id=? ORDER BY order_detail_id FOR UPDATE",orderId,merchantId);
        int inserted=0;
        for(Map<String,Object> fact:facts)inserted+=addReversal(fact,"UNSHIPPED_REFUND","package:"+packageId,number(fact.get("paid_quantity")),"package:"+packageId+":line:"+fact.get("order_detail_id"));
        return inserted;
    }

    public int recordReturnReceipt(String receiptId) {
        requireTransaction();
        List<Map<String, Object>> lines = jdbc.queryForList("SELECT l.order_detail_id,l.quantity,f.id,f.merchant_id,f.item_id,f.sku_id,f.paid_quantity,f.paid_at "
                + "FROM inventory_return_receipt_line l JOIN inventory_return_receipt r ON r.receipt_id=l.receipt_id "
                + "JOIN sales_line_fact f ON f.order_detail_id=l.order_detail_id WHERE l.receipt_id=? ORDER BY l.order_detail_id FOR UPDATE", receiptId);
        int inserted = 0;
        for (Map<String, Object> line : lines) {
            Map<String, Object> fact = new LinkedHashMap<>(line);
            inserted += addReversal(fact, "RETURN_RECEIVED", receiptId, number(line.get("quantity")),
                    "receipt:" + receiptId + ":line:" + line.get("order_detail_id"));
        }
        return inserted;
    }

    private int addReversal(Map<String, Object> fact, String type, String sourceRef, long requested, String factRef) {
        long orderLineId = number(fact.get("order_detail_id"));
        Long already = jdbc.queryForObject("SELECT COALESCE(SUM(quantity),0) FROM sales_reversal_fact WHERE order_detail_id=?", Long.class, orderLineId);
        long remaining = number(fact.get("paid_quantity")) - Objects.requireNonNull(already);
        long quantity = Math.min(requested, remaining);
        if (quantity <= 0) return 0;
        long merchant = number(fact.get("merchant_id")), item = number(fact.get("item_id")), sku = number(fact.get("sku_id"));
        int changed = jdbc.update("INSERT IGNORE INTO sales_reversal_fact(source_fact_ref,order_detail_id,merchant_id,item_id,sku_id,quantity,source_type,source_ref,global_xid) "
                        + "VALUES(?,?,?,?,?,?,?,?,?)", factRef, orderLineId, merchant, item, sku, quantity, type, sourceRef, RootContext.getXID());
        if (changed == 1) {
            LocalDate paidDay = localDateTime(fact.get("paid_at")).toLocalDate();
            int updated = jdbc.update("UPDATE sales_daily_aggregate SET reversed_quantity=reversed_quantity+?,revision=revision+1 "
                            + "WHERE merchant_id=? AND sku_id=? AND sales_day=? AND reversed_quantity+?<=paid_quantity",
                    quantity, merchant, sku, paidDay, quantity);
            if (updated != 1) throw new IllegalStateException("Sales aggregate does not match its source fact");
        }
        return changed;
    }

    private Map<String, Long> snapshotLines(String payload) {
        try {
            JsonNode lines = json.readTree(payload).path("lines");
            if (!lines.isArray()) return Collections.emptyMap();
            Map<String, Long> result = new HashMap<>();
            for (JsonNode line : lines) {
                if (!line.path("itemId").canConvertToLong() || !line.path("skuId").canConvertToLong()
                        || !line.path("num").canConvertToLong()) return Collections.emptyMap();
                String key = line.path("itemId").asLong() + ":" + line.path("skuId").asLong();
                result.merge(key, line.path("num").asLong(), Math::addExact);
            }
            return result;
        } catch (Exception invalid) { return Collections.emptyMap(); }
    }

    private static void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Sales facts must share the source business transaction");
    }
    private static LocalDateTime localDateTime(Object value) {
        if (value instanceof Timestamp) return ((Timestamp) value).toLocalDateTime();
        if (value instanceof LocalDateTime) return (LocalDateTime) value;
        throw new IllegalStateException("Sales fact timestamp has an unsupported JDBC type");
    }
    private static long number(Object value) { return value instanceof Number ? ((Number) value).longValue() : 0L; }
    private static boolean blank(String value) { return value == null || value.trim().isEmpty(); }
}
