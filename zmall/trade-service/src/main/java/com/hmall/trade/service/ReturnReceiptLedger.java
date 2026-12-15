package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import com.hmall.common.utils.UserContext;
import io.seata.core.context.RootContext;
import lombok.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class ReturnReceiptLedger {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate independent;
    private final GlobalCommitVerifier commits;

    public ReturnReceiptLedger(JdbcTemplate jdbc, PlatformTransactionManager manager, GlobalCommitVerifier commits) {
        this.jdbc = jdbc;
        this.commits = commits;
        independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        independent.setTimeout(10);
    }

    String attach(long orderId, long packageId, long caseId, long receiptId) {
        String xid = RootContext.getXID();
        Long actor = UserContext.getUser();
        if (actor == null || actor <= 0 || xid == null || xid.isBlank() || xid.length() > 128
                || !TransactionSynchronizationManager.isActualTransactionActive()) throw pending();
        RootContext.unbind();
        try {
            Integer changed = independent.execute(status -> jdbc.update("UPDATE order_return_case_receipt SET global_xid=? "
                            + "WHERE id=? AND order_id=? AND package_id=? AND case_id=? AND merchant_id=? "
                            + "AND state='PENDING' AND global_xid IS NULL", xid, receiptId, orderId, packageId, caseId, actor));
            if (changed == null || changed != 1) throw pending();
        } finally {
            RootContext.bind(xid);
        }
        return xid;
    }

    void requirePackageCleared(long packageId, Long except, boolean allowUnapplied) {
        var entries = jdbc.query("SELECT id,state,global_xid FROM order_return_case_receipt WHERE package_id=?",
                (row, index) -> new Fence(row.getLong(1), row.getString(2), row.getString(3)), packageId);
        for (Fence entry : entries) {
            if (except != null && entry.id == except) continue;
            if (allowUnapplied && "PENDING".equals(entry.state)) continue;
            if (!"SETTLED".equals(entry.state) || entry.xid == null || !commits.committed(entry.xid)) throw pending();
        }
    }

    ReceiptRow byKey(long orderId, long packageId, long caseId, String key) {
        var rows = query(orderId, packageId, caseId, "request_key", key);
        return rows.isEmpty() ? null : rows.get(0);
    }

    ReceiptRow byId(long orderId, long packageId, long caseId, long id) {
        var rows = query(orderId, packageId, caseId, "id", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<ReceiptRow> query(long orderId, long packageId, long caseId, String column, Object value) {
        return jdbc.query("SELECT id,case_version,payment_ledger_id,goods_minor,freight_minor,state,global_xid "
                        + "FROM order_return_case_receipt WHERE order_id=? AND package_id=? AND case_id=? AND " + column + "=?",
                (row, index) -> new ReceiptRow(row.getLong("id"), row.getLong("case_version"), row.getLong("payment_ledger_id"),
                        row.getLong("goods_minor"), row.getLong("freight_minor"), row.getString("state"), row.getString("global_xid")),
                orderId, packageId, caseId, value);
    }

    Map<Long, Integer> items(long id) {
        var quantities = new HashMap<Long, Integer>();
        jdbc.query("SELECT order_detail_id,received_quantity FROM order_return_case_receipt_line WHERE receipt_id=?",
                row -> { quantities.put(row.getLong(1), row.getInt(2)); }, id);
        return Map.copyOf(quantities);
    }

    private RefundOutcome outcome(String state, String xid, long goodsMinor, long freightMinor) {
        CommitState proof = xid == null ? CommitState.UNKNOWN : commits.status(xid);
        if ("SETTLED".equals(state) && proof == CommitState.COMMITTED) {
            return new RefundOutcome("SETTLED", Math.addExact(goodsMinor, freightMinor));
        }
        String status = "PENDING".equals(state) && proof == CommitState.ROLLED_BACK ? "ROLLED_BACK" : "PENDING";
        return new RefundOutcome(status, null);
    }

    ReceiptView publicView(ReceiptRow row) {
        var confirmed = outcome(row.state, row.xid, row.goodsMinor, row.freightMinor);
        return new ReceiptView(row.id, confirmed.status, confirmed.refundedMinor, items(row.id));
    }

    BuyerHistory recentForBuyer(long orderId, long packageId, long buyerId) {
        return recentForBuyer(orderId, packageId, buyerId, null);
    }

    BuyerHistory recentForBuyer(long orderId, long packageId, long buyerId, Long caseId) {
        return recentForBuyer(orderId, packageId, buyerId, caseId, null);
    }

    BuyerHistory recentForBuyer(long orderId, long packageId, long buyerId, Long caseId, Long before) {
        int limit = 20;
        var arguments = new ArrayList<Object>(List.of(orderId, packageId, buyerId));
        if (caseId != null) arguments.add(caseId);
        if (before != null) arguments.add(before);
        arguments.add(limit + 1);
        var rows = jdbc.query("SELECT r.id,r.case_id,r.goods_minor,r.freight_minor,r.state,r.global_xid "
                        + "FROM order_return_case_receipt r JOIN order_return_case c "
                        + "ON c.id=r.case_id AND c.order_id=r.order_id AND c.package_id=r.package_id "
                        + "WHERE r.order_id=? AND r.package_id=? AND c.buyer_id=?"
                        + (caseId == null ? "" : " AND r.case_id=?") + (before == null ? "" : " AND r.id<?")
                        + " ORDER BY r.id DESC LIMIT ?",
                (row, index) -> new BuyerRow(row.getLong("case_id"), row.getLong("id"),
                        row.getLong("goods_minor"), row.getLong("freight_minor"), row.getString("state"),
                        row.getString("global_xid")), arguments.toArray());
        var views = new ArrayList<BuyerBatch>();
        for (int index = 0; index < Math.min(rows.size(), limit); index++) {
            var row = rows.get(index);
            var confirmed = outcome(row.state, row.xid, row.goodsMinor, row.freightMinor);
            views.add(new BuyerBatch(row.caseId, row.receiptId, confirmed.status, confirmed.refundedMinor));
        }
        return new BuyerHistory(List.copyOf(views), rows.size() > limit);
    }

    public Set<Long> pendingBuyerPackages(long orderId, long buyerId, List<Long> packageIds) {
        if (packageIds.isEmpty()) return Set.of();
        var parameters = new ArrayList<Object>();
        parameters.add(orderId);
        parameters.add(buyerId);
        parameters.addAll(packageIds);
        var rows = jdbc.query("SELECT DISTINCT r.package_id,r.global_xid FROM order_return_case_receipt r "
                        + "JOIN order_return_case c ON c.id=r.case_id AND c.order_id=r.order_id AND c.package_id=r.package_id "
                        + "WHERE r.order_id=? AND c.buyer_id=? AND r.state='SETTLED' AND r.package_id IN ("
                        + String.join(",", Collections.nCopies(packageIds.size(), "?")) + ")",
                (row, index) -> new PackageProof(row.getLong("package_id"), row.getString("global_xid")),
                parameters.toArray());
        var pending = new HashSet<Long>();
        for (var row : rows) {
            if (!pending.contains(row.packageId) && (row.xid == null || !commits.committed(row.xid))) {
                pending.add(row.packageId);
            }
        }
        return Set.copyOf(pending);
    }

    MerchantHistory recentForMerchant(long orderId, long packageId, long merchantId, Long before) {
        int limit = 20;
        var rows = jdbc.query("SELECT r.id,r.case_id,r.request_key,r.case_version,r.payment_ledger_id,r.goods_minor,r.freight_minor,"
                        + "r.state,r.global_xid,i.state AS inventory_state,i.reason_code,t.status AS recovery_status,"
                        + "e.note AS explanation,c.note AS closure_note "
                        + "FROM order_return_case_receipt r LEFT JOIN order_return_case_inventory i ON i.receipt_id=r.id "
                        + "LEFT JOIN order_return_case_inventory_audit e ON e.receipt_id=i.receipt_id AND e.action='EXPLANATION' "
                        + "LEFT JOIN order_return_case_inventory_audit c ON c.receipt_id=i.receipt_id AND c.action='NO_RESTOCK' "
                        + "LEFT JOIN inventory_recovery_task t ON t.order_id=r.order_id "
                        + "AND t.reason=CONCAT('RETURN_RECEIVED:',i.inventory_receipt_id) "
                        + "WHERE r.order_id=? AND r.package_id=? AND r.merchant_id=? "
                        + "AND (? IS NULL OR r.id<?) ORDER BY r.id DESC LIMIT ?",
                (row, index) -> new HistoryRow(row.getLong("case_id"), row.getString("request_key"),
                        new ReceiptRow(row.getLong("id"), row.getLong("case_version"), row.getLong("payment_ledger_id"),
                                row.getLong("goods_minor"), row.getLong("freight_minor"), row.getString("state"), row.getString("global_xid")),
                        row.getString("inventory_state"), row.getString("recovery_status"), row.getString("reason_code"),
                        row.getString("explanation"), row.getString("closure_note")),
                orderId, packageId, merchantId, before, before, limit + 1);
        var views = new ArrayList<MerchantBatch>();
        for (int index = 0; index < Math.min(rows.size(), limit); index++) {
            var entry = rows.get(index);
            var receipt = publicView(entry.receipt);
            String inventory = "WAITING";
            String review = null;
            if ("SETTLED".equals(receipt.status)) {
                if ("NEEDS_REVIEW".equals(entry.inventoryState) && ReturnCaseInventoryReviewService.canReview(entry.reasonCode)) {
                    review = entry.closureNote != null ? "CLOSED_NO_RESTOCK"
                            : entry.explanation != null ? "AWAITING_PLATFORM" : "AWAITING_EXPLANATION";
                    inventory = entry.closureNote != null ? "CLOSED_NO_RESTOCK" : "NEEDS_REVIEW";
                } else if ("NEEDS_REVIEW".equals(entry.inventoryState) || "BLOCKED".equals(entry.recoveryStatus)) inventory = "NEEDS_REVIEW";
                else if ("SUCCEEDED".equals(entry.recoveryStatus)) inventory = "RESTORED";
                else if ("QUEUED".equals(entry.inventoryState)) inventory = "QUEUED";
            }
            views.add(new MerchantBatch(entry.caseId, entry.requestKey, inventory, review,
                    review == null ? null : entry.explanation, review == null ? null : entry.closureNote, receipt));
        }
        return new MerchantHistory(List.copyOf(views), rows.size() > limit);
    }

    static CheckoutException pending() {
        return new CheckoutException(409, "RETURN_RECEIPT_UNCONFIRMED", "已有实收批次待核对，请查询原批次，勿重复确认");
    }

    @Value
    private static class RefundOutcome {
        String status;
        Long refundedMinor;
    }

    @Value
    private static class BuyerRow {
        long caseId;
        long receiptId;
        long goodsMinor;
        long freightMinor;
        String state;
        String xid;
    }

    @Value
    private static class PackageProof {
        long packageId;
        String xid;
    }

    @Value
    public static class BuyerHistory {
        List<BuyerBatch> batches;
        boolean truncated;
    }

    @Value
    public static class BuyerBatch {
        long caseId;
        long receiptId;
        String status;
        Long refundedMinor;
    }

    @Value
    private static class Fence {
        long id;
        String state;
        String xid;
    }

    @Value
    static class ReceiptRow {
        long id;
        long caseVersion;
        long paymentLedgerId;
        long goodsMinor;
        long freightMinor;
        String state;
        String xid;
    }

    @Value
    private static class HistoryRow {
        long caseId;
        String requestKey;
        ReceiptRow receipt;
        String inventoryState;
        String recoveryStatus;
        String reasonCode;
        String explanation;
        String closureNote;
    }

    @Value
    public static class MerchantHistory {
        List<MerchantBatch> batches;
        boolean truncated;
    }

    @Value
    public static class MerchantBatch {
        long caseId;
        String requestKey;
        String inventoryStatus;
        String reviewState;
        String explanation;
        String closureNote;
        ReceiptView receipt;
    }

    @Value
    public static class ReceiptView {
        long id;
        String status;
        Long refundedMinor;
        Map<Long, Integer> quantities;
    }
}
