package com.hmall.trade.service;

import com.hmall.common.connector.GlobalCommitVerifier;
import com.hmall.common.enums.UserRole;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import lombok.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.function.LongPredicate;

@Service
public class ReturnCaseInventoryReviewService {
    private static final Set<String> MISSING_PROOF = Set.of(
            "MISSING_ORIGINAL_SKU_DEDUCTION", "ORIGINAL_SKU_DEDUCTION_ROLLED_BACK");
    private static final int PAGE_SIZE = 25;
    private final JdbcTemplate jdbc;
    private final StorePackageService packages;
    private final GlobalCommitVerifier commits;
    private final LongPredicate activeAdmin;

    @Autowired
    public ReturnCaseInventoryReviewService(JdbcTemplate jdbc, StorePackageService packages, GlobalCommitVerifier commits) {
        this(jdbc, packages, commits, actor -> jdbc.queryForList(
                "SELECT id FROM `hm-user`.`user` WHERE id=? AND role=? AND status=1",
                Long.class, actor, UserRole.PLATFORM_ADMIN).size() == 1);
    }

    ReturnCaseInventoryReviewService(JdbcTemplate jdbc, StorePackageService packages, GlobalCommitVerifier commits,
                                     LongPredicate activeAdmin) {
        this.jdbc = jdbc;
        this.packages = packages;
        this.commits = commits;
        this.activeAdmin = activeAdmin;
    }

    static boolean canReview(String reason) {
        return reason != null && MISSING_PROOF.contains(reason);
    }

    @Transactional(timeout = 10)
    public void explain(long orderId, long packageId, long receiptId, String note) {
        String normalized = text(note);
        var target = packages.returnPackage(orderId, packageId, true, true);
        if (jdbc.queryForList("SELECT id FROM order_return_case_receipt WHERE id=? AND order_id=? AND package_id=? "
                + "AND merchant_id=?", Long.class, receiptId, orderId, packageId, target.merchantId).size() != 1) {
            throw new ForbiddenException("无权访问该售后实收批次");
        }
        lockEligible(receiptId);
        String previous = auditNote(receiptId, "EXPLANATION");
        if (normalized.equals(previous)) return;
        if (previous != null || auditNote(receiptId, "NO_RESTOCK") != null) throw conflict();
        audit(receiptId, "EXPLANATION", target.merchantId, normalized);
    }

    @Transactional(timeout = 10)
    public void close(long receiptId, String note) {
        long actor = requireAdmin();
        String normalized = text(note);
        lockEligible(receiptId);
        String previous = auditNote(receiptId, "NO_RESTOCK");
        if (normalized.equals(previous)) return;
        if (previous != null || auditNote(receiptId, "EXPLANATION") == null) throw conflict();
        audit(receiptId, "NO_RESTOCK", actor, normalized);
    }

    public ReviewPage list(long after, boolean closed) {
        requireAdmin();
        if (after < 0) throw new IllegalArgumentException();
        var rows = jdbc.query("SELECT i.receipt_id,r.order_id,r.package_id,r.merchant_id,i.reason_code,"
                        + "e.note AS explanation,e.created_at AS explained_at,c.note AS closure_note,"
                        + "c.actor_id AS closed_by,c.created_at AS closed_at "
                        + "FROM order_return_case_inventory i JOIN order_return_case_receipt r ON r.id=i.receipt_id "
                        + "JOIN order_return_case_inventory_audit e ON e.receipt_id=i.receipt_id AND e.action='EXPLANATION' "
                        + "LEFT JOIN order_return_case_inventory_audit c ON c.receipt_id=i.receipt_id AND c.action='NO_RESTOCK' "
                        + "WHERE i.state='NEEDS_REVIEW' AND r.state='SETTLED' AND i.receipt_id>? AND "
                        + (closed ? "c.receipt_id IS NOT NULL" : "c.receipt_id IS NULL")
                        + " ORDER BY i.receipt_id LIMIT ?",
                (row, index) -> new ReviewRow(row.getLong("receipt_id"), row.getLong("order_id"),
                        row.getLong("package_id"), row.getLong("merchant_id"), row.getString("reason_code"),
                        row.getString("explanation"), row.getObject("explained_at", LocalDateTime.class),
                        row.getString("closure_note"), row.getObject("closed_by", Long.class),
                        row.getObject("closed_at", LocalDateTime.class)), after, PAGE_SIZE + 1);
        return new ReviewPage(List.copyOf(rows.subList(0, Math.min(rows.size(), PAGE_SIZE))), rows.size() > PAGE_SIZE);
    }

    private void lockEligible(long receiptId) {
        var reasons = jdbc.queryForList("SELECT reason_code FROM order_return_case_inventory WHERE receipt_id=? "
                + "AND state='NEEDS_REVIEW' AND inventory_receipt_id IS NULL FOR UPDATE", String.class, receiptId);
        if (reasons.size() != 1 || !canReview(reasons.get(0))) throw conflict();
        var decisions = jdbc.queryForList("SELECT global_xid FROM order_return_case_receipt WHERE id=? "
                + "AND state='SETTLED' AND global_xid IS NOT NULL", String.class, receiptId);
        if (decisions.size() != 1 || !commits.committed(decisions.get(0))) throw conflict();
    }

    private long requireAdmin() {
        Long actor = UserContext.getUser();
        if (actor == null || actor <= 0 || !activeAdmin.test(actor)) throw new ForbiddenException("权限不足");
        return actor;
    }

    private String auditNote(long receiptId, String action) {
        var notes = jdbc.queryForList("SELECT note FROM order_return_case_inventory_audit WHERE receipt_id=? "
                + "AND action=? FOR UPDATE", String.class, receiptId, action);
        return notes.isEmpty() ? null : notes.get(0);
    }

    private void audit(long receiptId, String action, long actor, String note) {
        jdbc.update("INSERT INTO order_return_case_inventory_audit(receipt_id,action,actor_id,note) VALUES (?,?,?,?)",
                receiptId, action, actor, note);
    }

    private static String text(String note) {
        if (note == null || note.isBlank() || note.length() > 500) throw new IllegalArgumentException();
        return note.strip();
    }

    private static CheckoutException conflict() {
        return new CheckoutException(409, "RETURN_INVENTORY_REVIEW_UNAVAILABLE", "该批次不符合凭证缺失结案条件，或已处理");
    }

    @Value
    public static class ReviewPage {
        List<ReviewRow> rows;
        boolean hasMore;
    }

    @Value
    public static class ReviewRow {
        long receiptId;
        long orderId;
        long packageId;
        long merchantId;
        String reasonCode;
        String explanation;
        LocalDateTime explainedAt;
        String closureNote;
        Long closedBy;
        LocalDateTime closedAt;
    }
}
