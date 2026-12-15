package com.hmall.user.service;

import com.hmall.user.domain.po.UserBalanceLedger;
import com.hmall.user.mapper.UserBalanceLedgerMapper;
import com.hmall.user.mapper.UserMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

@Slf4j
@Service
public class ReturnFreightSettlement {
    // The inventory reconciliation row is created only after global commit of the receipt.
    // Freight, wallet balances and the two ledger entries share one local MySQL transaction.
    private static final String ELIGIBLE =
            " FROM `hm-trade`.order_return_freight f JOIN `hm-trade`.order_return_case c ON c.id=f.case_id "
            + "JOIN `hm-trade`.`order` o ON o.id=c.order_id AND c.buyer_id=o.user_id "
            + "JOIN `hm-social`.shop s ON s.id=c.merchant_id AND s.user_id=f.confirmed_by "
            + "WHERE f.state IN ('APPROVED','INSUFFICIENT') AND c.status='COMPLETED' "
            + "AND f.waybill_hash=SHA2(JSON_ARRAY(c.carrier,c.tracking_number),256) "
            + "AND c.buyer_id>0 AND c.buyer_id<>f.confirmed_by "
            + "AND EXISTS (SELECT 1 FROM `hm-trade`.order_return_case_receipt r WHERE r.case_id=c.id AND r.state='SETTLED') "
            + "AND NOT EXISTS (SELECT 1 FROM `hm-trade`.order_return_case_receipt r "
            + "LEFT JOIN `hm-trade`.order_return_case_inventory i ON i.receipt_id=r.id "
            + "WHERE r.case_id=c.id AND r.state='SETTLED' AND i.receipt_id IS NULL) ";
    private final JdbcTemplate jdbc;
    private final UserMapper users;
    private final UserBalanceLedgerMapper ledger;
    private final TransactionTemplate transactions;
    private long cursor;

    public ReturnFreightSettlement(JdbcTemplate jdbc, UserMapper users, UserBalanceLedgerMapper ledger,
                                   PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.users = users;
        this.ledger = ledger;
        this.transactions = new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelayString = "${zmall.freight.retry-ms:30000}", initialDelay = 15000)
    public void settlePending() {
        var ids = jdbc.queryForList("SELECT f.case_id" + ELIGIBLE + "AND f.case_id>? ORDER BY f.case_id LIMIT 25",
                Long.class, cursor);
        for (long id : ids) {
            cursor = id;
            try {
                transactions.executeWithoutResult(status -> settle(id));
            } catch (RuntimeException failure) {
                log.warn("回寄运费等待重试，售后单 {}，{}", id, failure.getClass().getSimpleName());
            }
        }
        if (ids.size() < 25) cursor = 0;
    }

    private void settle(long id) {
        var rows = jdbc.queryForList("SELECT f.confirmed_by,c.buyer_id,f.amount_minor" + ELIGIBLE
                + "AND f.case_id=? FOR UPDATE", id);
        if (rows.isEmpty()) return;
        var row = rows.get(0);
        long merchant = ((Number)row.get("confirmed_by")).longValue();
        long buyer = ((Number)row.get("buyer_id")).longValue();
        int amount = ((Number)row.get("amount_minor")).intValue();
        var first = users.selectByIdForUpdate(Math.min(merchant, buyer));
        var second = users.selectByIdForUpdate(Math.max(merchant, buyer));
        if (first == null || second == null) throw new IllegalStateException("钱包不存在");
        long beforeMerchant = (merchant < buyer ? first : second).getBalance();
        long beforeBuyer = (merchant < buyer ? second : first).getBalance();
        if (beforeMerchant < amount) {
            jdbc.update("UPDATE `hm-trade`.order_return_freight SET state='INSUFFICIENT' WHERE case_id=?", id);
            return;
        }
        if (amount <= 0 || users.updateMoney(merchant, amount) != 1 || users.increaseMoney(buyer, amount) != 1) {
            throw new IllegalStateException("运费转账失败");
        }
        record(id, merchant, merchant, beforeMerchant, -amount);
        record(id, buyer, merchant, beforeBuyer, amount);
        if (jdbc.update("UPDATE `hm-trade`.order_return_freight SET state='PAID',settled_at=NOW(6) "
                + "WHERE case_id=? AND state IN ('APPROVED','INSUFFICIENT')", id) != 1) {
            throw new IllegalStateException("回寄运费状态冲突");
        }
    }

    private void record(long id, long account, long merchant, long before, long delta) {
        String type = delta < 0 ? "FREIGHT_OUT" : "FREIGHT_IN";
        String key = "return-freight:" + id + ":" + type;
        String hash;
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(
                    (key + ":" + account + ":" + delta).getBytes(StandardCharsets.UTF_8));
            hash = String.format("%064x", new java.math.BigInteger(1, bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        var entry = new UserBalanceLedger().setBusinessKey(key).setUserId(account).setOperationType(type)
                .setAmount(Math.abs(delta)).setDelta(delta).setBeforeBalance(before).setAfterBalance(before + delta)
                .setActorUserId(merchant).setCorrelationId("return-freight:" + id).setRequestHash(hash);
        if (ledger.insertLedgerEntry(entry) != 1) throw new IllegalStateException("回寄运费流水写入失败");
    }
}
