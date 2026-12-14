package com.hmall.trade.service;

import com.hmall.api.client.PayClient;
import com.hmall.api.client.UserClient;
import com.hmall.api.dto.PayOrderDTO;
import com.hmall.api.dto.WalletRefundDTO;
import com.hmall.common.exception.BadRequestException;
import com.hmall.trade.domain.po.Order;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Coordinates only verified wallet refunds; it never creates an external payment refund. */
@Service
@RequiredArgsConstructor
public class WalletOrderRefundService {
    private final PayClient payClient;
    private final UserClient userClient;

    public void refund(Order order, Long actorUserId) {
        refund(order, actorUserId, order == null ? null : order.getTotalFee(), "order:" + (order == null ? "null" : order.getId()) + ":full");
    }

    public void refund(Order order, Long actorUserId, Integer amount, String refundKey) {
        refund(order, actorUserId, amount, refundKey, null);
    }

    void refundAgainstLedger(Order order, long merchantId, int amount, String refundKey, long expectedLedgerId) {
        refund(order, merchantId, amount, refundKey, expectedLedgerId);
    }

    private void refund(Order order, Long actorUserId, Integer amount, String refundKey, Long expectedLedgerId) {
        if (amount == null || amount < 0 || order == null || order.getTotalFee() == null || amount > order.getTotalFee()) throw new BadRequestException("退款金额无效");
        if (amount == 0) return;
        PayOrderDTO payment = requireConfirmedPayment(order);
        if (expectedLedgerId != null && (!expectedLedgerId.equals(payment.getLedgerEntryId())
                || payment.getId() == null || payment.getId() <= 0)) {
            throw new BadRequestException("退款对应的付款凭证已变更");
        }

        WalletRefundDTO refund = new WalletRefundDTO();
        refund.setUserId(order.getUserId());
        refund.setPayOrderId(payment.getId());
        refund.setAmount(amount);
        refund.setRefundKey(refundKey);
        refund.setActorUserId(actorUserId);
        userClient.refundMoney(refund);
    }

    PayOrderDTO requireConfirmedPayment(Order order) {
        if (order == null || order.getId() == null || order.getUserId() == null
                || order.getTotalFee() == null || order.getTotalFee() <= 0) {
            throw new BadRequestException("订单退款信息不完整");
        }
        PayOrderDTO payment = payClient.queryPayOrderByBizOrderNo(order.getId());
        if (payment == null || !order.getId().equals(payment.getBizOrderNo())
                || !order.getUserId().equals(payment.getBizUserId())
                || !order.getTotalFee().equals(payment.getAmount())
                || !Integer.valueOf(3).equals(payment.getStatus())
                || !Integer.valueOf(5).equals(payment.getPayType())
                || !"CONFIRMED".equals(payment.getBalanceEvidence())
                || payment.getLedgerEntryId() == null || payment.getLedgerEntryId() <= 0) {
            throw new BadRequestException("退款前未找到匹配的已确认余额支付，拒绝创建钱包退款");
        }

        return payment;
    }
}
