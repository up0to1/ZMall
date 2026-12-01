package com.hmall.pay.service.impl;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.core.toolkit.StringUtils;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmall.api.client.UserClient;
import com.hmall.api.client.TradeClient;
import com.hmall.api.dto.DeductMoneyDTO;
import com.hmall.api.dto.WalletDebitEvidenceDTO;
import com.hmall.api.vo.MerchantOrderVO;
import com.hmall.common.constants.MqConstants;
import com.hmall.common.exception.BizIllegalException;
import com.hmall.common.exception.BadRequestException;
import com.hmall.common.exception.CommonException;
import com.hmall.common.utils.BeanUtils;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.common.utils.UserContext;
import com.hmall.pay.domain.dto.PayApplyDTO;
import com.hmall.pay.domain.dto.PayOrderFormDTO;
import com.hmall.pay.domain.po.PayOrder;
import com.hmall.pay.enums.PayStatus;
import com.hmall.pay.mapper.PayOrderMapper;
import com.hmall.pay.service.IPayOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import feign.FeignException;
import feign.RetryableException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.Supplier;

/**
 * <p>
 * 支付订单 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2023-05-16
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class PayOrderServiceImpl extends ServiceImpl<PayOrderMapper, PayOrder> implements IPayOrderService {

    private final UserClient userClient;
    private final TradeClient tradeClient;
    private final RabbitMqHelper rabbitMqHelper;
    private static final ObjectMapper USER_ERROR_MAPPER = new ObjectMapper();

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Override
    public int closeForOrderTimeout(long orderId, long userId, int amount) {
        if (orderId <= 0 || userId <= 0 || amount < 0) {
            throw new BadRequestException("超时关单参数无效");
        }
        return committedUpdate(() -> {
            baseMapper.reserveExpiredOrder(IdWorker.getId(), orderId, IdWorker.getId(), userId, amount);
            baseMapper.closeUnclaimedPayment(orderId, userId, amount);
            PayOrder payment = queryByBizOrderNo(orderId);
            if (payment == null || !Long.valueOf(userId).equals(payment.getBizUserId())
                    || !Integer.valueOf(amount).equals(payment.getAmount()) || payment.getStatus() == null) {
                throw new CommonException("无法确认支付单归属或状态", 409);
            }
            return payment.getStatus();
        });
    }

    @Override
    public String applyPayOrder(PayApplyDTO applyDTO) {
        Long currentUserId = requireCurrentUserId();
        if (applyDTO == null || applyDTO.getBizOrderNo() == null || applyDTO.getAmount() == null) {
            throw new BizIllegalException("支付申请信息不完整");
        }
        MerchantOrderVO businessOrder = tradeClient.queryOrderById(applyDTO.getBizOrderNo());
        if (businessOrder == null || businessOrder.getId() == null
                || !applyDTO.getBizOrderNo().equals(businessOrder.getId())
                || !currentUserId.equals(businessOrder.getUserId())) {
            throw new BizIllegalException("订单不存在或无权创建支付单");
        }
        if (businessOrder.getTotalFee() == null || !businessOrder.getTotalFee().equals(applyDTO.getAmount())) {
            throw new BizIllegalException("支付金额与订单金额不一致");
        }
        if (!Integer.valueOf(1).equals(businessOrder.getStatus())) {
            throw new CommonException("订单状态已变化，不能准备支付，请查询最新订单状态。", 409);
        }
        // 1.幂等性校验
        PayOrder payOrder = checkIdempotent(applyDTO);
        // 2.返回结果
        return payOrder.getId().toString();
    }

    @Override
    public void tryPayOrderByBalance(PayOrderFormDTO payOrderFormDTO) {
        Long currentUserId = requireCurrentUserId();
        // 1.查询支付单
        PayOrder po = getById(payOrderFormDTO.getId());
        if (po == null || po.getBizUserId() == null || !currentUserId.equals(po.getBizUserId())) {
            throw new BizIllegalException("支付单不存在或无权操作");
        }
        if (PayStatus.TRADE_CLOSED.equalsValue(po.getStatus()) && "ORDER_EXPIRED".equals(po.getResultCode())) {
            throw new CommonException("订单已超时关闭，无法支付", 409);
        }
        if (isUnresolved(po)) {
            throw unresolvedPayment(null);
        }
        // The read is only validation. The committed conditional update arbitrates instances.
        if(!PayStatus.WAIT_BUYER_PAY.equalsValue(po.getStatus())){
            // 订单不是未支付，状态异常
            throw new BizIllegalException("交易已支付或关闭！");
        }
        if (committedUpdate(() -> baseMapper.claimBalancePayment(po.getId(), currentUserId,
                po.getAmount(), po.getPayChannelCode())) != 1) {
            throw unresolvedPayment(null);
        }
        try {
            userClient.deductMoney(new DeductMoneyDTO(payOrderFormDTO.getPw(), po.getAmount(), po.getId()));
        } catch (RuntimeException failure) {
            String rejection = knownDebitRejection(failure);
            if (rejection != null) {
                try {
                    if (recordOutcome(po, PayStatus.WAIT_BUYER_PAY, "BALANCE_REJECTED", rejection, null, null) != 1) {
                        throw unresolvedPayment(failure);
                    }
                } catch (RuntimeException persistenceFailure) {
                    retainUnknown(po, persistenceFailure);
                    throw unresolvedPayment(persistenceFailure);
                }
                throw new BadRequestException(rejection);
            }
            retainUnknown(po, failure);
            throw unresolvedPayment(failure);
        }
        WalletDebitEvidenceDTO evidence;
        try {
            evidence = queryDebitEvidence(po);
        } catch (RuntimeException evidenceFailure) {
            retainUnknown(po, evidenceFailure);
            throw unresolvedPayment(evidenceFailure);
        }
        if (!isConfirmedEvidence(evidence, po) || !Long.valueOf(0).equals(evidence.getRefundedAmount())) {
            RuntimeException mismatch = new IllegalStateException("余额扣款已返回，但没有匹配的成功流水证据");
            retainUnknown(po, mismatch);
            throw unresolvedPayment(mismatch);
        }
        try {
            confirmPayment(po, evidence);
        } catch (RuntimeException persistenceFailure) {
            retainUnknown(po, persistenceFailure);
            throw unresolvedPayment(persistenceFailure);
        }
        publishPaymentSuccess(po);
    }

    private WalletDebitEvidenceDTO queryDebitEvidence(PayOrder order) {
        return userClient.queryDebitEvidence(order.getId(), order.getBizUserId(), order.getAmount());
    }

    private boolean isConfirmedEvidence(WalletDebitEvidenceDTO evidence, PayOrder order) {
        if (evidence == null || !"CONFIRMED".equals(evidence.getOutcome())
                || evidence.getLedgerEntryId() == null || evidence.getLedgerEntryId() <= 0
                || !order.getBizUserId().equals(evidence.getUserId())
                || !order.getId().equals(evidence.getPayOrderId())
                || evidence.getAmount() == null || evidence.getAmount() != order.getAmount().longValue()
                || evidence.getDelta() == null || evidence.getDelta() != -order.getAmount().longValue()
                || evidence.getBeforeBalance() == null || evidence.getAfterBalance() == null) return false;
        return evidence.getAfterBalance() == evidence.getBeforeBalance() - order.getAmount().longValue();
    }

    @Override
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${hm.pay.reconcile-delay-ms:30000}")
    public void reconcileDueBalances() {
        for (PayOrder payment : baseMapper.dueBalancePayments()) {
            try {
                int previous = payment.getReconcileAttempts();
                if (baseMapper.claimEvidenceCheck(payment.getId(), previous) == 1) {
                    reconcileClaim(payment, previous + 1);
                }
            } catch (RuntimeException ex) {
                log.warn("Balance reconciliation deferred for payment {}", payment.getId(), ex);
            }
        }
    }

    private void reconcileClaim(PayOrder payment, int attempt) {
        String code = "BALANCE_MANUAL";
        String reason = "证据查证次数已耗尽，请人工复核";
        Long ledger = null;
        if (attempt <= 6) {
            try {
                WalletDebitEvidenceDTO wallet = queryDebitEvidence(payment);
                MerchantOrderVO trade = tradeClient.balanceOrderEvidence(payment.getBizOrderNo());
                if (!"balance".equals(payment.getPayChannelCode()) || payment.getAmount() == null
                        || payment.getAmount() <= 0 || trade == null
                        || !java.util.Objects.equals(payment.getBizOrderNo(), trade.getId())
                        || !java.util.Objects.equals(payment.getBizUserId(), trade.getUserId())
                        || !payment.getAmount().equals(trade.getTotalFee()) || !Integer.valueOf(1).equals(trade.getStatus())) {
                    code = "BALANCE_CONFLICT";
                    reason = "支付信息与待支付订单不匹配";
                } else if (wallet == null || "NOT_FOUND".equals(wallet.getOutcome())
                        || ("CONFIRMED".equals(wallet.getOutcome()) && wallet.getRefundedAmount() == null)) {
                    if (attempt < 6) code = "BALANCE_RECHECK";
                    reason = "扣款或退款证据不完整";
                } else if (!isConfirmedEvidence(wallet, payment) || wallet.getRefundedAmount() != 0L
                        || (payment.getLedgerEntryId() != null && !payment.getLedgerEntryId().equals(wallet.getLedgerEntryId()))) {
                    code = "BALANCE_CONFLICT";
                    reason = "扣款流水冲突或已退款";
                } else {
                    code = "BALANCE_SUCCESS";
                    reason = "订单与钱包扣款流水已核对";
                    ledger = wallet.getLedgerEntryId();
                }
            } catch (RuntimeException unavailable) {
                if (attempt < 6) code = "BALANCE_RECHECK";
                reason = "订单或钱包查证暂不可用";
            }
        }
        int changed = baseMapper.finishEvidenceCheck(payment.getId(), attempt, ledger == null ? 5 : 3, code, reason, ledger);
        if (changed == 1 && ledger != null) publishPaymentSuccess(payment);
    }

    private void confirmPayment(PayOrder order, WalletDebitEvidenceDTO evidence) {
        if (committedUpdate(() -> baseMapper.transitionBalancePayment(order.getId(), order.getBizUserId(),
                PayStatus.TRADE_SUCCESS.getValue(), "BALANCE_SUCCESS", "余额扣款流水已确认", LocalDateTime.now(),
                evidence.getLedgerEntryId())) != 1) throw unresolvedPayment(null);
    }

    private void publishPaymentSuccess(PayOrder po) {
        try {
            rabbitMqHelper.sendMessageWithConfirm(MqConstants.PAY_DIRECT_EXCHANGE, MqConstants.PAY_SUCCESS_KEY, po.getBizOrderNo(), 3);
        } catch (Exception e) {
            log.error("支付成功的消息发送失败，支付单id：{}， 交易单id：{}", po.getId(), po.getBizOrderNo(), e);
        }
    }

    private int committedUpdate(Supplier<Integer> update) {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return transaction.execute(status -> update.get());
    }

    private int recordOutcome(PayOrder order, PayStatus status, String code, String message,
                              LocalDateTime successTime, Long ledgerEntryId) {
        return committedUpdate(() -> baseMapper.transitionBalancePayment(order.getId(), order.getBizUserId(),
                status.getValue(), code, message, successTime, ledgerEntryId));
    }

    private void retainUnknown(PayOrder order, RuntimeException failure) {
        try {
            recordOutcome(order, PayStatus.UNKNOWN, "BALANCE_UNKNOWN", "扣款结果未知，禁止自动重试，需核对流水", null, null);
        } catch (RuntimeException persistenceFailure) {
            // The earlier PROCESSING commit remains a durable fence even if this write fails.
            failure.addSuppressed(persistenceFailure);
            log.error("无法记录未知扣款结果，保留处理中状态: payOrderId={}", order.getId(), persistenceFailure);
        }
    }

    private boolean isUnresolved(PayOrder order) {
        return PayStatus.PROCESSING.equalsValue(order.getStatus()) || PayStatus.UNKNOWN.equalsValue(order.getStatus());
    }

    private CommonException unresolvedPayment(Throwable cause) {
        return new CommonException("订单支付状态处理中或结果尚未确认，请查询订单状态，勿重复支付。", cause, 409);
    }

    /** Only these exact user-service rejection envelopes prove that no debit occurred. */
    private String knownDebitRejection(RuntimeException failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < 16; depth++, current = current.getCause()) {
            if (current instanceof RetryableException) return null;
            if (!(current instanceof FeignException)) continue;
            FeignException response = (FeignException) current;
            if (response.status() != 500) return null;
            try {
                JsonNode body = USER_ERROR_MAPPER.readTree(response.contentUTF8());
                if (body == null || body.path("code").asInt(-1) != 500) return null;
                String message = body.path("msg").asText("");
                return "用户密码错误".equals(message) || "扣款失败，余额不足！".equals(message) ? message : null;
            } catch (IOException invalidResponse) {
                return null;
            }
        }
        return null;
    }

    private PayOrder checkIdempotent(PayApplyDTO applyDTO) {
        // 1.首先查询支付单
        PayOrder oldOrder = queryByBizOrderNo(applyDTO.getBizOrderNo());
        // 2.判断是否存在
        if (oldOrder == null) {
            // 不存在支付单，说明是第一次，写入新的支付单并返回
            PayOrder payOrder = buildPayOrder(applyDTO);
            payOrder.setPayOrderNo(IdWorker.getId());
            save(payOrder);
            return payOrder;
        }
        if (!requireCurrentUserId().equals(oldOrder.getBizUserId())) {
            throw new BizIllegalException("支付单不存在或无权操作");
        }
        if (isUnresolved(oldOrder)) throw unresolvedPayment(null);
        // 3.旧单已经存在，判断是否支付成功
        if (PayStatus.TRADE_SUCCESS.equalsValue(oldOrder.getStatus())) {
            // 已经支付成功，抛出异常
            throw new BizIllegalException("订单已经支付！");
        }
        // 4.旧单已经存在，判断是否已经关闭
        if (PayStatus.TRADE_CLOSED.equalsValue(oldOrder.getStatus())) {
            throw new CommonException("订单已关闭，无法准备支付", 409);
        }
        // 5.旧单已经存在，判断支付渠道是否一致
        if (!StringUtils.equals(oldOrder.getPayChannelCode(), applyDTO.getPayChannelCode())) {
            // 支付渠道不一致，需要重置数据，然后重新申请支付单
            PayOrder payOrder = buildPayOrder(applyDTO);
            payOrder.setId(oldOrder.getId());
            payOrder.setQrCodeUrl("");
            if (baseMapper.resetPayOrderChannel(payOrder) != 1) throw unresolvedPayment(null);
            payOrder.setPayOrderNo(oldOrder.getPayOrderNo());
            return payOrder;
        }
        // 6.旧单已经存在，且可能是未支付或未提交，且支付渠道一致，直接返回旧数据
        return oldOrder;
    }

    private PayOrder buildPayOrder(PayApplyDTO payApplyDTO) {
        // 1.数据转换
        PayOrder payOrder = BeanUtils.toBean(payApplyDTO, PayOrder.class);
        // 2.初始化数据
        payOrder.setPayOverTime(LocalDateTime.now().plusMinutes(120L));
        payOrder.setStatus(PayStatus.WAIT_BUYER_PAY.getValue());
        payOrder.setBizUserId(UserContext.getUser());
        payOrder.setBalanceEvidence("NONE");
        return payOrder;
    }
    public PayOrder queryByBizOrderNo(Long bizOrderNo) {
        return lambdaQuery()
                .eq(PayOrder::getBizOrderNo, bizOrderNo)
                .one();
    }

    @Override
    public List<PayOrder> queryPayOrdersForCurrentUser() {
        Long currentUserId = requireCurrentUserId();
        return lambdaQuery().eq(PayOrder::getBizUserId, currentUserId).list();
    }

    @Override
    public PayOrder queryPayOrderForCurrentUser(Long bizOrderNo) {
        Long currentUserId = requireCurrentUserId();
        return lambdaQuery().eq(PayOrder::getBizOrderNo, bizOrderNo)
                .eq(PayOrder::getBizUserId, currentUserId).one();
    }

    private Long requireCurrentUserId() {
        Long currentUserId = UserContext.getUser();
        if (currentUserId == null || currentUserId <= 0) {
            throw new BizIllegalException("请先登录");
        }
        return currentUserId;
    }
}
