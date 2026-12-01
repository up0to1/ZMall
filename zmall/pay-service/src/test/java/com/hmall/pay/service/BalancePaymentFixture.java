package com.hmall.pay.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.hmall.api.client.TradeClient;
import com.hmall.api.client.UserClient;
import com.hmall.api.dto.DeductMoneyDTO;
import com.hmall.api.dto.WalletDebitEvidenceDTO;
import com.hmall.common.utils.RabbitMqHelper;
import com.hmall.pay.domain.po.PayOrder;
import com.hmall.pay.mapper.PayOrderMapper;
import com.hmall.pay.service.impl.PayOrderServiceImpl;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.springframework.beans.BeanUtils;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import static org.mockito.Mockito.*;

/** Transactional mapper boundary, not a database: no SQL/driver/isolation acceptance claim. */
final class BalancePaymentFixture implements AutoCloseable {
    final Store store = new Store();
    final UserClient users = mock(UserClient.class);
    final TradeClient trades = mock(TradeClient.class);
    final RabbitMqHelper messages = mock(RabbitMqHelper.class);
    final AtomicInteger debitAttempts = new AtomicInteger();
    final AtomicInteger wallet = new AtomicInteger(10000);
    final java.util.concurrent.atomic.AtomicReference<WalletDebitEvidenceDTO> walletEvidence =
            new java.util.concurrent.atomic.AtomicReference<>();
    final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    final PayOrderMapper mapper;
    final PayOrderServiceImpl first;
    final PayOrderServiceImpl second;
    Runnable beforeReset;
    java.util.concurrent.CyclicBarrier pendingReads;
    boolean failSuccessWrite;
    boolean failUnknownWrite;

    BalancePaymentFixture() {
        var builder = new MapperBuilderAssistant(new MybatisConfiguration(), "balance-fixture");
        builder.setCurrentNamespace(PayOrderMapper.class.getName());
        TableInfoHelper.initTableInfo(builder, PayOrder.class);
        mapper = mock(PayOrderMapper.class, invocation -> {
            Object[] args = invocation.getArguments();
            switch (invocation.getMethod().getName()) {
                case "selectById":
                    PayOrder snapshot = store.read();
                    if (pendingReads != null) pendingReads.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    return snapshot;
                case "selectOne": return store.read();
                case "reserveExpiredOrder": return null; // The fixture already has this business order.
                case "closeUnclaimedPayment":
                    store.write(row -> {
                        if (!row.getBizOrderNo().equals(args[0]) || !row.getBizUserId().equals(args[1])
                                || !row.getAmount().equals(args[2]) || Boolean.TRUE.equals(row.getIsDelete())
                                || (row.getStatus() != 0 && row.getStatus() != 1)) return 0;
                        row.setStatus(2).setResultCode("ORDER_EXPIRED");
                        return 1;
                    });
                    return null;
                case "claimBalancePayment":
                    return store.write(row -> {
                        if (!row.getId().equals(args[0]) || !row.getBizUserId().equals(args[1])
                                || row.getStatus() != 1 || Boolean.TRUE.equals(row.getIsDelete())) return 0;
                        row.setStatus(4).setResultCode("BALANCE_PROCESSING").setReconcileAttempts(0); return 1;
                    });
                case "transitionBalancePayment":
                    if ((int) args[2] == 3 && failSuccessWrite) throw new IllegalStateException("success store unavailable");
                    if ((int) args[2] == 5 && failUnknownWrite) throw new IllegalStateException("unknown store unavailable");
                    return store.write(row -> {
                        if (!row.getId().equals(args[0]) || !row.getBizUserId().equals(args[1])
                                || (row.getStatus() != 4 && row.getStatus() != 5)) return 0;
                        row.setStatus((Integer) args[2]).setResultCode((String) args[3]).setResultMsg((String) args[4]);
                        row.setPaySuccessTime((java.time.LocalDateTime) args[5]).setLedgerEntryId((Long) args[6]);
                        if ((Integer) args[2] == 3 && args[6] != null) row.setBalanceEvidence("CONFIRMED");
                        if (row.getReconcileAttempts() == null) row.setReconcileAttempts(0);
                        row.setReconcileAttempts(row.getReconcileAttempts() + 1).setReconcileAfter(null);
                        return 1;
                    });
                case "resetPayOrderChannel":
                    if (beforeReset != null) beforeReset.run();
                    return store.write(row -> {
                        if (row.getStatus() != 0 && row.getStatus() != 1) return 0;
                        PayOrder replacement = (PayOrder) args[0];
                        row.setStatus(1).setPayChannelCode(replacement.getPayChannelCode()); return 1;
                    });
                // Baseline implementation: a debit happens before this legacy success update.
                case "update": return store.write(row -> { row.setStatus(3); return 1; });
                case "updateById":
                    if (beforeReset != null) beforeReset.run();
                    return store.write(row -> { row.setStatus(((PayOrder) args[0]).getStatus()); return 1; });
                default: return RETURNS_DEFAULTS.answer(invocation);
            }
        });
        doAnswer(invocation -> {
            debitAttempts.incrementAndGet(); recordDebit((DeductMoneyDTO) invocation.getArgument(0)); return null;
        }).when(users).deductMoney(any());
        when(users.queryDebitEvidence(anyLong(), anyLong(), anyInt()))
                .thenAnswer(invocation -> walletEvidence.get());
        context.registerBean(PayOrderMapper.class, () -> mapper);
        context.registerBean(Store.class, () -> store);
        context.registerBean("first", PayOrderServiceImpl.class, () -> new PayOrderServiceImpl(users, trades, messages));
        context.registerBean("second", PayOrderServiceImpl.class, () -> new PayOrderServiceImpl(users, trades, messages));
        context.refresh();
        first = context.getBean("first", PayOrderServiceImpl.class);
        second = context.getBean("second", PayOrderServiceImpl.class);
    }

    @Override public void close() { context.close(); }

    void recordDebit(DeductMoneyDTO command) {
        long before = wallet.get();
        wallet.addAndGet(-command.getAmount());
        WalletDebitEvidenceDTO evidence = new WalletDebitEvidenceDTO();
        evidence.setOutcome("CONFIRMED");
        evidence.setLedgerEntryId(5001L);
        evidence.setRefundedAmount(0L);
        evidence.setUserId(41L);
        evidence.setPayOrderId(command.getPayOrderId());
        evidence.setAmount(command.getAmount().longValue());
        evidence.setDelta(-command.getAmount().longValue());
        evidence.setBeforeBalance(before);
        evidence.setAfterBalance(before - command.getAmount());
        walletEvidence.set(evidence);
    }

    /** Real Spring transaction propagation; the persisted row and remote wallet are separate resources. */
    static final class Store extends AbstractPlatformTransactionManager {
        private PayOrder committed = new PayOrder().setId(700L).setBizOrderNo(900L).setPayOrderNo(701L)
                .setBizUserId(41L).setStatus(1).setAmount(1200).setPayType(5).setPayChannelCode("balance").setIsDelete(false);
        private final ReentrantLock rowLock = new ReentrantLock();
        private final ThreadLocal<Tx> current = new ThreadLocal<>();
        boolean failNextClaimCommit;
        static final class Tx { PayOrder pending; boolean locked; }
        static final class Handle { Tx tx; Handle(Tx tx) { this.tx = tx; } }
        PayOrder read() {
            Tx tx = current.get();
            synchronized (this) { return copy(tx != null && tx.pending != null ? tx.pending : committed); }
        }
        synchronized PayOrder committed() { return copy(committed); }
        void seedStatus(int status) { rowLock.lock(); try { synchronized (this) { committed.setStatus(status); } } finally { rowLock.unlock(); } }
        int write(Function<PayOrder, Integer> mutation) {
            Tx tx = current.get();
            if (tx == null) {
                rowLock.lock();
                try { synchronized (this) { PayOrder next = copy(committed); int changed = mutation.apply(next); if (changed == 1) committed = next; return changed; } }
                finally { rowLock.unlock(); }
            }
            if (!tx.locked) { rowLock.lock(); tx.locked = true; }
            synchronized (this) {
                PayOrder next = copy(tx.pending == null ? committed : tx.pending);
                int changed = mutation.apply(next); if (changed == 1) tx.pending = next; return changed;
            }
        }
        private static PayOrder copy(PayOrder row) { PayOrder copy = new PayOrder(); BeanUtils.copyProperties(row, copy); return copy; }
        @Override protected Object doGetTransaction() { return new Handle(current.get()); }
        @Override protected boolean isExistingTransaction(Object transaction) { return ((Handle) transaction).tx != null; }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) { Tx tx = new Tx(); ((Handle) transaction).tx = tx; current.set(tx); }
        @Override protected Object doSuspend(Object transaction) { Tx tx = ((Handle) transaction).tx; ((Handle) transaction).tx = null; current.remove(); return tx; }
        @Override protected void doResume(Object transaction, Object resources) { ((Handle) transaction).tx = (Tx) resources; current.set((Tx) resources); }
        @Override protected void doCommit(DefaultTransactionStatus status) {
            Tx tx = ((Handle) status.getTransaction()).tx;
            if (tx.pending != null) {
                if (failNextClaimCommit && tx.pending.getStatus() == 4) { failNextClaimCommit = false; throw new IllegalStateException("claim commit failed"); }
                synchronized (this) { committed = copy(tx.pending); }
            }
        }
        @Override protected void doRollback(DefaultTransactionStatus status) { /* Discard local writes only. */ }
        @Override protected void doSetRollbackOnly(DefaultTransactionStatus status) { throw new IllegalStateException("unexpected joined rollback"); }
        @Override protected void doCleanupAfterCompletion(Object transaction) { Tx tx = ((Handle) transaction).tx; current.remove(); if (tx.locked) rowLock.unlock(); }
    }
}
