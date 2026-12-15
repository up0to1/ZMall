package com.hmall.trade.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.hmall.trade.service.ReturnCaseWorkflow.Actor;
import com.hmall.trade.service.ReturnCaseWorkflow.State;
import com.hmall.trade.service.ReturnReceiptLedger.ReceiptView;
import com.hmall.trade.service.StorePackageService.ReturnPackage;
import io.seata.spring.annotation.GlobalTransactional;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ReturnReceiptTransactions {
    private final JdbcTemplate jdbc;
    private final StorePackageService packages;
    private final ReturnCaseService cases;
    private final OrderReturnPaymentEvidence evidence;
    private final WalletOrderRefundService wallet;
    private final ReturnReceiptLedger ledger;

    @Transactional(rollbackFor = Exception.class)
    public Claim reserve(long orderId, long packageId, long caseId, long expectedVersion,
                         String key, Map<Long, Integer> lines) {
        requireKey(key);
        var quantities = ReturnCaseService.quantities(lines);
        ReturnPackage target = packages.returnPackage(orderId, packageId, true, true);
        var previous = ledger.byKey(orderId, packageId, caseId, key);
        if (previous != null) {
            if (!ledger.items(previous.getId()).equals(quantities)) {
                throw new CheckoutException(409, "RETURN_RECEIPT_KEY_CONFLICT", "原批次的实收数量与本次不同，请核对");
            }
            return new Claim(false, ledger.publicView(previous));
        }
        ledger.requirePackageCleared(packageId, null, false);
        Plan plan = plan(target, caseId, expectedVersion, quantities);
        long id = IdWorker.getId();
        jdbc.update("INSERT INTO order_return_case_receipt (id,order_id,package_id,case_id,merchant_id,request_key,"
                        + "case_version,payment_ledger_id,goods_minor,freight_minor,state) VALUES (?,?,?,?,?,?,?,?,?,?,'PENDING')",
                id, orderId, packageId, caseId, target.merchantId, key, expectedVersion, plan.paymentLedgerId,
                plan.money.goodsMinor, plan.money.freightMinor);
        var rows = new ArrayList<Object[]>(quantities.size());
        quantities.forEach((lineId, quantity) -> rows.add(new Object[]{id, lineId, quantity}));
        jdbc.batchUpdate("INSERT INTO order_return_case_receipt_line (receipt_id,order_detail_id,received_quantity) VALUES (?,?,?)", rows);
        return new Claim(true, new ReceiptView(id, "PENDING", null, quantities));
    }

    @GlobalTransactional(rollbackFor = Exception.class)
    @Transactional(rollbackFor = Exception.class)
    public void settle(long orderId, long packageId, long caseId, long receiptId) {
        String xid = ledger.attach(orderId, packageId, caseId, receiptId);
        ReturnPackage target = packages.returnPackage(orderId, packageId, true, true);
        var receipt = ledger.byId(orderId, packageId, caseId, receiptId);
        if (receipt == null || !"PENDING".equals(receipt.getState()) || !xid.equals(receipt.getXid())) {
            throw ReturnReceiptLedger.pending();
        }
        ledger.requirePackageCleared(packageId, receiptId, false);
        var quantities = ledger.items(receiptId);
        Plan plan = plan(target, caseId, receipt.getCaseVersion(), quantities);
        if (plan.paymentLedgerId != receipt.getPaymentLedgerId() || plan.money.goodsMinor != receipt.getGoodsMinor()
                || plan.money.freightMinor != receipt.getFreightMinor()) throw mismatch();

        for (var item : quantities.entrySet()) {
            if (jdbc.update("UPDATE order_return_case_line SET received_quantity=received_quantity+? "
                            + "WHERE case_id=? AND order_detail_id=? AND requested_quantity-received_quantity>=?",
                    item.getValue(), caseId, item.getKey(), item.getValue()) != 1) throw changed();
        }
        if (jdbc.update("UPDATE order_return_case SET status=?,version=version+1 WHERE id=? AND version=?",
                plan.next.name(), caseId, receipt.getCaseVersion()) != 1) throw changed();
        packages.recordReceiptRefund(target, plan.money.totalMinor, plan.packageComplete);
        if (jdbc.update("UPDATE order_return_case_receipt SET state='SETTLED',settled_at=NOW(6) "
                + "WHERE id=? AND state='PENDING' AND global_xid=?", receiptId, xid) != 1) {
            throw ReturnReceiptLedger.pending();
        }
        wallet.refundAgainstLedger(target.order, target.merchantId, Math.toIntExact(plan.money.totalMinor),
                "return-receipt:" + receiptId, plan.paymentLedgerId);
    }

    @Transactional(readOnly = true)
    public ReceiptView status(long orderId, long packageId, long caseId, String key) {
        requireKey(key);
        packages.returnPackage(orderId, packageId, true, false);
        var receipt = ledger.byKey(orderId, packageId, caseId, key);
        if (receipt == null) throw new CheckoutException(404, "RETURN_RECEIPT_NOT_FOUND", "未找到原实收批次");
        return ledger.publicView(receipt);
    }

    @Transactional(readOnly = true)
    public ReturnReceiptLedger.MerchantHistory merchantHistory(long orderId, long packageId) {
        return merchantHistory(orderId, packageId, null);
    }

    @Transactional(readOnly = true)
    public ReturnReceiptLedger.MerchantHistory merchantHistory(long orderId, long packageId, Long before) {
        var target = packages.returnPackage(orderId, packageId, true, false);
        return ledger.recentForMerchant(orderId, packageId, target.merchantId, before);
    }

    @Transactional(readOnly = true)
    public ReturnReceiptLedger.BuyerHistory buyerHistory(long orderId, long packageId) {
        return buyerHistory(orderId, packageId, null);
    }

    @Transactional(readOnly = true)
    public ReturnReceiptLedger.BuyerHistory buyerHistory(long orderId, long packageId, Long before) {
        var target = packages.returnPackage(orderId, packageId, false, false);
        return ledger.recentForBuyer(orderId, packageId, target.order.getUserId(), null, before);
    }

    private Plan plan(ReturnPackage target, long caseId, long expectedVersion, Map<Long, Integer> quantities) {
        var view = cases.view(target.order.getId(), target.id, caseId);
        if (expectedVersion != view.getVersion() || !ReturnCaseService.SHIPPED.contains(target.status)) throw changed();
        long requested = 0;
        long received = 0;
        long submitted = 0;
        for (var line : view.getLines()) {
            int delta = quantities.getOrDefault(line.getOrderDetailId(), 0);
            if (delta > line.getRequestedQuantity() - line.getReceivedQuantity()) throw changed();
            requested += line.getRequestedQuantity();
            received += line.getReceivedQuantity();
            submitted += delta;
        }
        if (submitted != quantities.values().stream().mapToLong(Integer::longValue).sum()) throw changed();
        State next;
        try {
            next = ReturnCaseWorkflow.receive(State.valueOf(view.getStatus()), Actor.MERCHANT, requested, received, submitted);
        } catch (IllegalArgumentException invalid) {
            throw changed();
        }

        var paid = evidence.confirmedPackage(target.order, target.id).orElseThrow(ReturnReceiptTransactions::mismatch);
        if (paid.paidMinor != target.paidMinor || paid.merchantId != target.merchantId) throw mismatch();
        var previouslyReceived = new HashMap<Long, Integer>();
        jdbc.query("SELECT l.order_detail_id,SUM(l.received_quantity) AS received "
                        + "FROM order_return_case_receipt_line l JOIN order_return_case_receipt r ON r.id=l.receipt_id "
                        + "WHERE r.package_id=? AND r.state='SETTLED' GROUP BY l.order_detail_id",
                row -> { previouslyReceived.put(row.getLong(1), Math.toIntExact(row.getLong(2))); }, target.id);
        List<ReturnRefundAllocation.Line> allocation = new ArrayList<>(paid.lines.size());
        var remaining = new HashMap<>(quantities);
        boolean complete = true;
        for (var paidLine : paid.lines) {
            int prior = previouslyReceived.getOrDefault(paidLine.orderDetailId, 0);
            previouslyReceived.remove(paidLine.orderDetailId);
            Integer delta = remaining.remove(paidLine.orderDetailId);
            int updated = Math.addExact(prior, delta == null ? 0 : delta);
            complete &= updated == paidLine.purchasedQuantity;
            allocation.add(new ReturnRefundAllocation.Line(paidLine.orderDetailId, paidLine.goodsPaidMinor,
                    paidLine.purchasedQuantity, prior, updated));
        }
        if (!remaining.isEmpty() || !previouslyReceived.isEmpty()) throw mismatch();
        try {
            var money = ReturnRefundAllocation.quote(paid.paidMinor, paid.chargedFreightMinor, target.refundedMinor, allocation);
            return new Plan(next, paid.paymentLedgerEntryId, money, complete);
        } catch (IllegalArgumentException invalid) {
            throw mismatch();
        }
    }

    private static void requireKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_.-]{8,80}")) {
            throw new CheckoutException(400, "RETURN_RECEIPT_INVALID", "请核对本次实收批次号");
        }
    }

    private static CheckoutException mismatch() {
        return new CheckoutException(409, "RETURN_REFUND_EVIDENCE_CHANGED", "包裹金额或收货凭证不一致，请转平台核对");
    }

    private static CheckoutException changed() {
        return new CheckoutException(409, "RETURN_RECEIPT_STATE_CHANGED", "售后状态或可收数量已变更，请刷新核对");
    }

    @Value
    public static class Claim {
        boolean created;
        ReceiptView receipt;
    }

    @Value
    private static class Plan {
        State next;
        long paymentLedgerId;
        ReturnRefundAllocation.Quote money;
        boolean packageComplete;
    }
}
