package com.hmall.trade.service;

import com.hmall.trade.service.ReturnReceiptLedger.ReceiptView;
import io.seata.core.context.RootContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class ReturnReceiptService {
    private final ReturnReceiptTransactions transactions;
    private final ObjectProvider<SeataDecisionJournal> journals;

    public ReceiptView receive(long orderId, long packageId, long caseId, long version,
                               String key, Map<Long, Integer> quantities) {
        if (RootContext.getXID() != null || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw ReturnReceiptLedger.pending();
        }
        SeataDecisionJournal journal = journals.getIfAvailable();
        if (journal == null || !journal.isReadable()) {
            throw new CheckoutException(503, "RETURN_REFUND_PROOF_UNAVAILABLE", "暂无法确认退款事务，请稍后再确认实收");
        }
        var claim = transactions.reserve(orderId, packageId, caseId, version, key, quantities);
        if (!claim.isCreated()) return claim.getReceipt();
        try {
            transactions.settle(orderId, packageId, caseId, claim.getReceipt().getId());
        } catch (RuntimeException uncertain) {
            log.warn("Return receipt settlement requires verification: {}", uncertain.getClass().getSimpleName());
        }
        return transactions.status(orderId, packageId, caseId, key);
    }

    public ReceiptView status(long orderId, long packageId, long caseId, String key) {
        return transactions.status(orderId, packageId, caseId, key);
    }

    public ReturnReceiptLedger.MerchantHistory merchantHistory(long orderId, long packageId) {
        return transactions.merchantHistory(orderId, packageId);
    }

    public ReturnReceiptLedger.BuyerHistory buyerHistory(long orderId, long packageId) {
        return transactions.buyerHistory(orderId, packageId);
    }

    public ReturnReceiptLedger.BuyerHistory buyerHistory(long orderId, long packageId, Long before) {
        return transactions.buyerHistory(orderId, packageId, before);
    }

    public ReturnReceiptLedger.MerchantHistory merchantHistory(long orderId, long packageId, Long before) {
        return transactions.merchantHistory(orderId, packageId, before);
    }
}
