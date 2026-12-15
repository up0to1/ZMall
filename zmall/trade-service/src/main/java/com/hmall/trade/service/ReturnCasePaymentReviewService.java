package com.hmall.trade.service;

import com.hmall.common.enums.UserRole;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.mapper.OrderMapper;
import com.hmall.trade.service.ReturnCaseWorkflow.Actor;
import com.hmall.trade.service.ReturnCaseWorkflow.State;
import lombok.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.function.LongPredicate;

@Service
public class ReturnCasePaymentReviewService {
    private static final int PAGE_SIZE = 25;
    private final JdbcTemplate jdbc;
    private final OrderMapper orders;
    private final OrderReturnPaymentEvidence evidence;
    private final ReturnReceiptLedger receipts;
    private final LongPredicate activeAdmin;

    @Autowired
    public ReturnCasePaymentReviewService(JdbcTemplate jdbc, OrderMapper orders, OrderReturnPaymentEvidence evidence,
                                          ReturnReceiptLedger receipts) {
        this(jdbc, orders, evidence, receipts, actor -> jdbc.queryForList(
                "SELECT id FROM `hm-user`.`user` WHERE id=? AND role=? AND status=1",
                Long.class, actor, UserRole.PLATFORM_ADMIN).size() == 1);
    }

    ReturnCasePaymentReviewService(JdbcTemplate jdbc, OrderMapper orders, OrderReturnPaymentEvidence evidence,
                                   ReturnReceiptLedger receipts, LongPredicate activeAdmin) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.evidence = evidence;
        this.receipts = receipts;
        this.activeAdmin = activeAdmin;
    }

    private long requireAdmin() {
        Long actor = UserContext.getUser();
        if (actor == null || actor <= 0 || !activeAdmin.test(actor)) throw new ForbiddenException("权限不足");
        return actor;
    }

    public ReviewPage list(long after, boolean resolved) {
        requireAdmin();
        if (after < 0) throw new IllegalArgumentException();
        var rows = jdbc.query("SELECT c.id,c.order_id,c.package_id,c.merchant_id,c.reason,c.version,c.created_at,"
                        + "a.decision,a.note,a.actor_id,a.resolved_at FROM order_return_case c "
                        + "LEFT JOIN order_return_case_resolution a ON a.case_id=c.id WHERE c.id>? AND "
                        + (resolved ? "a.case_id IS NOT NULL" : "c.status='NEEDS_REVIEW' AND a.case_id IS NULL")
                        + " ORDER BY c.id LIMIT ?",
                (row, index) -> new Review(row.getLong("id"), row.getLong("order_id"), row.getLong("package_id"),
                        row.getLong("merchant_id"), row.getString("reason"), row.getLong("version"),
                        row.getObject("created_at", LocalDateTime.class), row.getString("decision"), row.getString("note"),
                        row.getObject("actor_id", Long.class), row.getObject("resolved_at", LocalDateTime.class)),
                after, PAGE_SIZE + 1);
        return new ReviewPage(List.copyOf(rows.subList(0, Math.min(rows.size(), PAGE_SIZE))), rows.size() > PAGE_SIZE);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, timeout = 15)
    public void resolve(long caseId, long version, Decision decision, String note) {
        long actor = requireAdmin();
        if (caseId <= 0 || version <= 0 || decision == null || note == null || note.isBlank() || note.length() > 500) {
            throw new IllegalArgumentException();
        }
        String normalized = note.strip();
        // Match the lock order used by buyer withdrawal and merchant receipt processing.
        var bindings = jdbc.query("SELECT order_id,package_id FROM order_return_case WHERE id=?",
                (row, index) -> new long[]{row.getLong(1), row.getLong(2)}, caseId);
        if (bindings.isEmpty()) throw changed();
        long orderId = bindings.get(0)[0], packageId = bindings.get(0)[1];
        if (jdbc.queryForList("SELECT id FROM `order` WHERE id=? FOR UPDATE", Long.class, orderId).isEmpty()) throw changed();
        var parcels = jdbc.query("SELECT merchant_id,status,paid_amount FROM order_store_package "
                        + "WHERE id=? AND order_id=? FOR UPDATE",
                (row, index) -> new Parcel(row.getLong(1), row.getInt(2), row.getLong(3)), packageId, orderId);
        if (parcels.isEmpty()) throw changed();
        var parcel = parcels.get(0);
        var cases = jdbc.query("SELECT status,version,buyer_id FROM order_return_case "
                        + "WHERE id=? AND order_id=? AND package_id=? AND merchant_id=? FOR UPDATE",
                (row, index) -> new CaseRow(row.getString(1), row.getLong(2), row.getLong(3)),
                caseId, orderId, packageId, parcel.merchantId);
        if (cases.isEmpty()) throw changed();
        var prior = jdbc.query("SELECT actor_id,case_version,decision,note FROM order_return_case_resolution "
                        + "WHERE case_id=? FOR UPDATE",
                (row, index) -> actor == row.getLong(1) && version == row.getLong(2)
                        && decision.name().equals(row.getString(3)) && normalized.equals(row.getString(4)), caseId);
        if (!prior.isEmpty()) {
            if (prior.get(0)) return;
            throw changed();
        }
        var current = cases.get(0);
        if (!State.NEEDS_REVIEW.name().equals(current.status) || version != current.version) throw changed();
        receipts.requirePackageCleared(packageId, null, false);
        Long ledger = null;
        if (decision == Decision.RESUME) {
            var order = orders.selectById(orderId);
            if (order == null || !Long.valueOf(current.buyerId).equals(order.getUserId())
                    || !StorePackageService.usesReturnCaseFlow(order) || !ReturnCaseService.SHIPPED.contains(parcel.status)) {
                throw changed();
            }
            try {
                evidence.reconcileHistoricalBasis(order);
                var paid = evidence.confirmedPackage(order, packageId).orElseThrow(ReturnCasePaymentReviewService::missing);
                if (paid.merchantId != parcel.merchantId || paid.paidMinor != parcel.paidMinor
                        || paid.paymentLedgerEntryId <= 0) throw missing();
                ledger = paid.paymentLedgerEntryId;
            } catch (BadRequestException unverified) {
                throw missing();
            }
        }
        State next = ReturnCaseWorkflow.resolve(State.valueOf(current.status), Actor.PLATFORM, decision == Decision.RESUME, ledger);
        if (jdbc.update("UPDATE order_return_case SET status=?,version=version+1 "
                        + "WHERE id=? AND status='NEEDS_REVIEW' AND version=?", next.name(), caseId, version) != 1) throw changed();
        jdbc.update("INSERT INTO order_return_case_resolution(case_id,case_version,actor_id,decision,note,payment_ledger_id) "
                + "VALUES (?,?,?,?,?,?)", caseId, version, actor, decision.name(), normalized, ledger);
    }

    private static CheckoutException changed() {
        return new CheckoutException(409, "RETURN_CASE_STATE_CHANGED", "售后单已变更，请刷新核对");
    }

    private static CheckoutException missing() {
        return new CheckoutException(409, "RETURN_PAYMENT_UNVERIFIED", "支付或商品分摊凭证仍不匹配");
    }

    public enum Decision { RESUME, CLOSE }

    @Value
    private static class Parcel {
        long merchantId;
        int status;
        long paidMinor;
    }

    @Value
    private static class CaseRow {
        String status;
        long version;
        long buyerId;
    }

    @Value
    public static class ReviewPage {
        List<Review> reviews;
        boolean hasMore;
    }

    @Value
    public static class Review {
        long caseId;
        long orderId;
        long packageId;
        long merchantId;
        String reason;
        long version;
        LocalDateTime createdAt;
        String decision;
        String note;
        Long actorId;
        LocalDateTime resolvedAt;
    }
}
