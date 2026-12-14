package com.hmall.trade.service;

import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Service
public class OrderReturnPaymentEvidence {
    private final JdbcTemplate jdbc;
    private final WalletOrderRefundService wallet;

    public OrderReturnPaymentEvidence(JdbcTemplate jdbc, WalletOrderRefundService wallet) {
        this.jdbc = jdbc;
        this.wallet = wallet;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void captureCheckout(Order order, List<OrderDetail> details, Set<Long> couponItems) {
        if (order == null || order.getId() == null || order.getId() <= 0 || order.getTotalFee() == null
                || order.getDiscountAmount() == null || details == null || details.isEmpty() || couponItems == null) {
            throw new IllegalStateException("Checkout is missing return evidence inputs");
        }
        var charges = new ArrayList<ReturnPaymentBasis.ChargeLine>();
        var merchants = new HashSet<Long>();
        for (OrderDetail detail : details) {
            if (detail == null || !order.getId().equals(detail.getOrderId()) || detail.getId() == null
                    || detail.getId() <= 0 || detail.getMerchantId() == null || detail.getMerchantId() <= 0
                    || detail.getItemId() == null || detail.getItemId() <= 0 || detail.getNum() == null
                    || detail.getNum() <= 0 || detail.getPrice() == null || detail.getPrice() < 0) {
                throw new IllegalStateException("Persisted checkout line is incomplete");
            }
            merchants.add(detail.getMerchantId());
            charges.add(new ReturnPaymentBasis.ChargeLine(detail.getId(), detail.getMerchantId(),
                    (long) detail.getPrice() * detail.getNum(), couponItems.contains(detail.getItemId())));
        }
        var packageTotals = new HashMap<Long, Long>();
        for (Long merchant : merchants) {
            var settlement = MerchantOrderProfit.allocate(order, details, 0, merchant);
            if (settlement != null) {
                packageTotals.put(merchant, settlement.getSales());
            }
        }
        var allocated = ReturnPaymentBasis.freeze(order.getTotalFee(), order.getDiscountAmount(), charges, packageTotals);
        jdbc.update("INSERT INTO order_return_payment_basis "
                        + "(order_id,checkout_coupon_id,checkout_goods_minor,checkout_discount_minor,charged_freight_minor,allocation_status) "
                        + "VALUES (?,?,?,?,0,?)",
                order.getId(), order.getCouponId(), order.getTotalFee(), order.getDiscountAmount(),
                allocated.isPresent() ? "MATCHED" : "MANUAL_REVIEW");
        var rows = new ArrayList<Object[]>();
        for (int index = 0; index < charges.size(); index++) {
            var charge = charges.get(index);
            rows.add(new Object[]{order.getId(), charge.orderLineId, charge.merchantId, details.get(index).getNum(),
                    charge.grossMinor, charge.couponApplies, allocated.map(amounts -> amounts.get(charge.orderLineId)).orElse(null)});
        }
        jdbc.batchUpdate("INSERT INTO order_return_payment_line "
                + "(order_id,order_detail_id,merchant_id,purchased_quantity,gross_minor,coupon_applies,goods_paid_minor) "
                + "VALUES (?,?,?,?,?,?,?)", rows);
    }

    Optional<ConfirmedPackage> confirmedPackage(Order order, long packageId) {
        if (order == null || order.getId() == null || order.getId() <= 0 || order.getUserId() == null
                || order.getTotalFee() == null || order.getTotalFee() <= 0 || packageId <= 0) {
            return Optional.empty();
        }
        var headers = jdbc.query("SELECT p.merchant_id, p.paid_amount, b.charged_freight_minor "
                        + "FROM order_return_payment_basis b JOIN order_store_package p ON p.order_id=b.order_id "
                        + "JOIN `order` o ON o.id=b.order_id AND o.total_fee=b.checkout_goods_minor "
                        + "WHERE b.order_id=? AND p.id=? AND o.user_id=? AND b.checkout_goods_minor=? "
                        + "AND b.allocation_status='MATCHED'",
                (row, index) -> new long[]{row.getLong("merchant_id"), row.getLong("paid_amount"), row.getLong("charged_freight_minor")},
                order.getId(), packageId, order.getUserId(), order.getTotalFee());
        if (headers.size() != 1) {
            return Optional.empty();
        }
        long[] header = headers.get(0);
        if (header[0] <= 0 || header[1] < 0 || header[1] > order.getTotalFee() || header[2] != 0) {
            return Optional.empty();
        }
        var lines = jdbc.query("SELECT d.id,d.num,b.goods_paid_minor FROM order_detail d "
                        + "LEFT JOIN order_return_payment_line b ON b.order_detail_id=d.id AND b.order_id=d.order_id "
                        + "AND b.merchant_id=d.merchant_id AND b.purchased_quantity=d.num "
                        + "WHERE d.order_id=? AND d.merchant_id=? ORDER BY d.id",
                (row, index) -> new PaidLine(row.getLong("id"), row.getInt("num"),
                        row.getObject("goods_paid_minor", Long.class)), order.getId(), header[0]);
        long remaining = header[1];
        if (lines.isEmpty()) {
            return Optional.empty();
        }
        for (PaidLine line : lines) {
            if (line.orderDetailId <= 0 || line.purchasedQuantity <= 0 || line.goodsPaidMinor == null
                    || line.goodsPaidMinor < 0 || line.goodsPaidMinor > remaining) {
                return Optional.empty();
            }
            remaining -= line.goodsPaidMinor;
        }
        if (remaining != 0) {
            return Optional.empty();
        }
        var payment = wallet.requireConfirmedPayment(order);
        return Optional.of(new ConfirmedPackage(header[0], header[1], header[2], payment.getLedgerEntryId(), List.copyOf(lines)));
    }

    static final class PaidLine {
        final long orderDetailId;
        final int purchasedQuantity;
        final Long goodsPaidMinor;

        PaidLine(long orderDetailId, int purchasedQuantity, Long goodsPaidMinor) {
            this.orderDetailId = orderDetailId;
            this.purchasedQuantity = purchasedQuantity;
            this.goodsPaidMinor = goodsPaidMinor;
        }
    }

    static final class ConfirmedPackage {
        final long merchantId;
        final long paidMinor;
        final long chargedFreightMinor;
        final long paymentLedgerEntryId;
        final List<PaidLine> lines;

        ConfirmedPackage(long merchantId, long paidMinor, long chargedFreightMinor, long paymentLedgerEntryId, List<PaidLine> lines) {
            this.merchantId = merchantId;
            this.paidMinor = paidMinor;
            this.chargedFreightMinor = chargedFreightMinor;
            this.paymentLedgerEntryId = paymentLedgerEntryId;
            this.lines = lines;
        }
    }
}
