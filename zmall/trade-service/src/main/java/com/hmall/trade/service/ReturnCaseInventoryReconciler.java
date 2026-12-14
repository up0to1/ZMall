package com.hmall.trade.service;

import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import com.hmall.trade.domain.po.OrderDetail;
import io.seata.core.context.RootContext;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

@Service
@Slf4j
public class ReturnCaseInventoryReconciler {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final InventoryRecoveryService recovery;
    private long scanAfter;

    public ReturnCaseInventoryReconciler(JdbcTemplate jdbc, PlatformTransactionManager manager,
                                         InventoryRecoveryService recovery) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(manager);
        this.recovery = recovery;
    }

    public synchronized int reconcilePending(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("回寄核验批次必须为 1–100");
        if (RootContext.getXID() != null || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("回寄库存核验不得加入退款事务");
        }
        var candidates = candidates(scanAfter, limit);
        if (candidates.isEmpty() && scanAfter != 0) candidates = candidates(0, limit);
        int completed = 0;
        for (ReceiptKey key : candidates) {
            scanAfter = key.id;
            try {
                if (Boolean.TRUE.equals(transactions.execute(status -> reconcileLocked(key)))) completed++;
            } catch (RuntimeException unavailable) {
                log.warn("Return stock reconciliation deferred: {}", unavailable.getClass().getSimpleName());
            }
        }
        if (candidates.size() < limit) scanAfter = 0;
        return completed;
    }

    private List<ReceiptKey> candidates(long after, int limit) {
        return jdbc.query("SELECT r.id,r.order_id FROM order_return_case_receipt r "
                        + "LEFT JOIN order_return_case_inventory i ON i.receipt_id=r.id "
                        + "WHERE r.id>? AND r.state='SETTLED' AND i.receipt_id IS NULL ORDER BY r.id LIMIT ?",
                (row, index) -> new ReceiptKey(row.getLong("id"), row.getLong("order_id")), after, limit);
    }

    private boolean reconcileLocked(ReceiptKey key) {
        var inventoryModes = jdbc.queryForList("SELECT inventory_mode FROM `order` WHERE id=? FOR UPDATE",
                String.class, key.orderId);
        var sources = jdbc.query("SELECT package_id,case_id,merchant_id,global_xid FROM order_return_case_receipt "
                        + "WHERE id=? AND order_id=? AND state='SETTLED' FOR UPDATE",
                (row, index) -> new Source(row.getLong(1), row.getLong(2), row.getLong(3), row.getString(4)),
                key.id, key.orderId);
        if (sources.size() != 1 || !jdbc.queryForList("SELECT receipt_id FROM order_return_case_inventory "
                + "WHERE receipt_id=? FOR UPDATE", Long.class, key.id).isEmpty()) return false;
        Source source = sources.get(0);
        if (source.xid == null || !recovery.globalCommitted(source.xid)) return false;
        if (inventoryModes.size() != 1 || !"SKU".equals(inventoryModes.get(0))) {
            return review(key.id, "MISSING_ORIGINAL_SKU_DEDUCTION");
        }
        if (jdbc.queryForList("SELECT id FROM order_store_package WHERE order_id=? AND id=? AND merchant_id=? FOR UPDATE",
                Long.class, key.orderId, source.packageId, source.merchantId).size() != 1
                || jdbc.queryForList("SELECT id FROM order_return_case WHERE id=? AND order_id=? AND package_id=? AND merchant_id=? FOR UPDATE",
                        Long.class, source.caseId, key.orderId, source.packageId, source.merchantId).size() != 1) {
            return review(key.id, "RETURN_SCOPE_MISMATCH");
        }

        var deductions = jdbc.query("SELECT deduct_payload,global_xid FROM sku_order_inventory WHERE order_id=?",
                (row, index) -> new Deduction(row.getString(1), row.getString(2)), key.orderId);
        if (deductions.size() != 1 || deductions.get(0).payload == null) {
            return review(key.id, "MISSING_ORIGINAL_SKU_DEDUCTION");
        }
        Deduction deduction = deductions.get(0);
        CommitState proof = recovery.globalOutcome(deduction.xid);
        if (proof == CommitState.ROLLED_BACK) return review(key.id, "ORIGINAL_SKU_DEDUCTION_ROLLED_BACK");
        if (proof != CommitState.COMMITTED) return false;

        var orderDetails = jdbc.query("SELECT id,item_id,sku_id,merchant_id,num FROM order_detail WHERE order_id=? ORDER BY id",
                (row, index) -> new OrderDetail().setId(row.getLong("id")).setItemId(row.getObject("item_id", Long.class))
                        .setSkuId(row.getObject("sku_id", Long.class)).setMerchantId(row.getObject("merchant_id", Long.class))
                        .setNum(row.getObject("num", Integer.class)), key.orderId);
        var original = StorePackageService.verifiedPackage(key.orderId, source.merchantId, orderDetails, List.of(deduction.payload));
        if (original == null) return review(key.id, "MISSING_ORIGINAL_SKU_DEDUCTION");

        var bySku = new HashMap<Long, InventoryCommandLineDTO>();
        original.getLines().forEach(line -> bySku.put(line.getSkuId(), line));
        var owned = new HashMap<Long, InventoryCommandLineDTO>();
        for (OrderDetail line : orderDetails) {
            if (line.getMerchantId() == source.merchantId) owned.put(line.getId(), bySku.get(line.getSkuId()));
        }
        var received = jdbc.query("SELECT order_detail_id,received_quantity FROM order_return_case_receipt_line "
                        + "WHERE receipt_id=? ORDER BY order_detail_id",
                (row, index) -> new Quantity(row.getLong(1), row.getInt(2)), key.id);
        if (received.isEmpty()) return review(key.id, "MISSING_ACTUAL_RECEIPT_LINES");

        String receiptId = UUID.nameUUIDFromBytes(("zmall:return-case:" + key.id).getBytes(StandardCharsets.UTF_8)).toString();
        StringBuilder fingerprint = new StringBuilder().append(key.orderId).append(':').append(key.id);
        var rows = new ArrayList<Object[]>(received.size());
        for (Quantity item : received) {
            InventoryCommandLineDTO originalLine = owned.get(item.orderDetailId);
            if (originalLine == null || item.amount <= 0) return review(key.id, "RETURN_SCOPE_MISMATCH");
            Long previouslyReceived = jdbc.queryForObject("SELECT COALESCE(SUM(l.quantity),0) FROM inventory_return_receipt_line l "
                            + "JOIN inventory_return_receipt r ON r.receipt_id=l.receipt_id WHERE r.order_id=? AND l.order_line_ref=?",
                    Long.class, key.orderId, originalLine.getOrderLineRef());
            if (previouslyReceived == null || previouslyReceived < 0 || previouslyReceived > originalLine.getNum()
                    || item.amount > originalLine.getNum() - previouslyReceived) {
                return review(key.id, "ORIGINAL_DEDUCTION_QUANTITY_EXCEEDED");
            }
            fingerprint.append('|').append(item.orderDetailId).append(':').append(originalLine.getSkuId()).append(':').append(item.amount);
            rows.add(new Object[]{UUID.randomUUID().toString(), receiptId, item.orderDetailId, originalLine.getOrderLineRef(),
                    originalLine.getItemId(), originalLine.getSkuId(), item.amount});
        }
        jdbc.update("INSERT INTO inventory_return_receipt (receipt_id,merchant_id,receipt_key,order_id,payload_hash,global_xid) "
                        + "VALUES (?,?,?,?,?,?)", receiptId, source.merchantId, "case-receipt~" + key.id, key.orderId,
                sha256(fingerprint.toString()), source.xid);
        jdbc.batchUpdate("INSERT INTO inventory_return_receipt_line (line_id,receipt_id,order_detail_id,order_line_ref,item_id,sku_id,quantity) "
                + "VALUES (?,?,?,?,?,?,?)", rows);
        recovery.enqueueReturnReceipt(receiptId);
        jdbc.update("INSERT INTO order_return_case_inventory(receipt_id,state,inventory_receipt_id) VALUES (?,'QUEUED',?)", key.id, receiptId);
        return true;
    }

    private boolean review(long id, String reason) {
        jdbc.update("INSERT INTO order_return_case_inventory(receipt_id,state,reason_code) VALUES (?,'NEEDS_REVIEW',?)", id, reason);
        return true;
    }

    private static String sha256(String payload) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte value : bytes) hex.append(Character.forDigit((value & 0xff) >>> 4, 16)).append(Character.forDigit(value & 0xf, 16));
            return hex.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException(error);
        }
    }

    @Value
    private static class ReceiptKey {
        long id;
        long orderId;
    }

    @Value
    private static class Source {
        long packageId;
        long caseId;
        long merchantId;
        String xid;
    }

    @Value
    private static class Deduction {
        String payload;
        String xid;
    }

    @Value
    private static class Quantity {
        long orderDetailId;
        int amount;
    }
}
