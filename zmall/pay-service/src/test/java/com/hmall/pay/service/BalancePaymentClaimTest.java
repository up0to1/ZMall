package com.hmall.pay.service;

import com.hmall.api.vo.MerchantOrderVO;
import com.hmall.api.dto.DeductMoneyDTO;
import com.hmall.common.constants.MqConstants;
import com.hmall.common.exception.BizIllegalException;
import com.hmall.common.exception.CommonException;
import com.hmall.common.utils.UserContext;
import com.hmall.pay.domain.dto.PayApplyDTO;
import com.hmall.pay.domain.dto.PayOrderFormDTO;
import com.hmall.pay.service.impl.PayOrderServiceImpl;
import feign.FeignException;
import feign.Request;
import feign.Response;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BalancePaymentClaimTest {
    BalancePaymentFixture fixture;
    @BeforeEach void setup() { fixture = new BalancePaymentFixture(); UserContext.setUser(41L); }
    @AfterEach void cleanup() { UserContext.removeUser(); fixture.close(); }
    private PayOrderFormDTO form(String password) { return PayOrderFormDTO.builder().id(700L).pw(password).build(); }
    private Throwable pay(PayOrderServiceImpl service) {
        UserContext.setUser(41L);
        try { service.tryPayOrderByBalance(form("secret")); return null; }
        catch (Throwable error) { return error; }
        finally { UserContext.removeUser(); }
    }

    @Test void timeoutClosesPreparedPaymentBeforeAStalePaymentAttemptCanDebit() {
        assertEquals(2, fixture.first.closeForOrderTimeout(900L, 41L, 1200));
        assertEquals(2, fixture.second.closeForOrderTimeout(900L, 41L, 1200));
        assertEquals(409, assertThrows(CommonException.class,
                () -> fixture.second.tryPayOrderByBalance(form("secret"))).getCode());
        assertEquals(10000, fixture.wallet.get());
        assertEquals(0, fixture.debitAttempts.get());
    }

    @ParameterizedTest @ValueSource(ints = {3, 4, 5})
    void timeoutCannotOverwriteConfirmedOrUnresolvedPayment(int status) {
        fixture.store.seedStatus(status);
        assertEquals(status, fixture.first.closeForOrderTimeout(900L, 41L, 1200));
        assertEquals(status, fixture.store.committed().getStatus());
    }

    @Test void mismatchedOrderSnapshotCannotCloseAnotherBuyersPayment() {
        assertThrows(CommonException.class, () -> fixture.first.closeForOrderTimeout(900L, 42L, 1200));
        assertThrows(CommonException.class, () -> fixture.first.closeForOrderTimeout(900L, 41L, 1201));
        assertEquals(1, fixture.store.committed().getStatus());
    }

    // A missing pre-debit claim lets the second instance invoke the wallet while the first is blocked.
    @Test void twoInstancesShareOneCommittedClaimAndOnlyOneRemoteDebit() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        fixture.pendingReads = new CyclicBarrier(2); // Both instances validate the same stale WAIT snapshot.
        doAnswer(invocation -> {
            int attempt = fixture.debitAttempts.incrementAndGet();
            if (attempt == 1) { entered.countDown(); if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test barrier timeout"); }
            fixture.recordDebit((DeductMoneyDTO) invocation.getArgument(0)); return null;
        }).when(fixture.users).deductMoney(any());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Future<Throwable> first = pool.submit(() -> { try { return pay(fixture.first); } finally { completed.countDown(); } });
        Future<Throwable> second = pool.submit(() -> { try { return pay(fixture.second); } finally { completed.countDown(); } });
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(completed.await(5, TimeUnit.SECONDS), "the losing claim must fail while the winner's remote call is pending");
            assertEquals(4, fixture.store.committed().getStatus());
        } finally { release.countDown(); pool.shutdown(); }
        Throwable firstResult = first.get(5, TimeUnit.SECONDS), secondResult = second.get(5, TimeUnit.SECONDS);
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(1, fixture.debitAttempts.get(), "only one instance may cross the debit boundary");
        assertEquals(8800, fixture.wallet.get());
        assertTrue((firstResult == null) != (secondResult == null), "one success, one rejected claim");
        Throwable rejected = firstResult == null ? secondResult : firstResult;
        assertInstanceOf(CommonException.class, rejected);
        assertEquals(409, ((CommonException) rejected).getCode());
        assertEquals(3, fixture.store.committed().getStatus());
        verify(fixture.messages, times(1)).sendMessageWithConfirm(MqConstants.PAY_DIRECT_EXCHANGE, MqConstants.PAY_SUCCESS_KEY, 900L, 3);
    }

    // Rolling back the caller must not erase a claim or an unknown remote debit outcome.
    @Test void timedOutDebitRemainsFencedForEvidenceReconciliation() {
        doAnswer(invocation -> {
            fixture.debitAttempts.incrementAndGet(); fixture.recordDebit((DeductMoneyDTO) invocation.getArgument(0));
            throw new BizIllegalException("用户服务不可用，扣款失败", new SocketTimeoutException("reply lost after debit"));
        }).when(fixture.users).deductMoney(any());
        assertThrows(CommonException.class, () -> fixture.first.tryPayOrderByBalance(form("secret")));
        assertEquals(5, fixture.store.committed().getStatus());
        assertEquals(1, fixture.debitAttempts.get());
        assertEquals(8800, fixture.wallet.get());
        verifyNoInteractions(fixture.messages);
    }

    @ParameterizedTest @ValueSource(strings = {"用户密码错误", "扣款失败，余额不足！"})
    void explicitNoDebitRejectionCanBeCorrected(String message) {
        doAnswer(invocation -> {
            fixture.debitAttempts.incrementAndGet();
            DeductMoneyDTO command = invocation.getArgument(0);
            if ("wrong".equals(command.getPw())) throw userRejection(message);
            assertEquals("corrected", command.getPw());
            fixture.recordDebit(command); return null;
        }).when(fixture.users).deductMoney(any());
        CommonException rejected = assertThrows(CommonException.class, () -> new TransactionTemplate(fixture.store).execute(status -> {
            fixture.first.tryPayOrderByBalance(form("wrong")); return null;
        }));
        assertEquals(400, rejected.getCode(), "known non-debit rejections must remain distinguishable from unknown");
        assertEquals(message, rejected.getMessage());
        assertEquals(1, fixture.store.committed().getStatus());
        assertEquals(10000, fixture.wallet.get());
        fixture.second.tryPayOrderByBalance(form("corrected"));
        assertEquals(3, fixture.store.committed().getStatus());
        assertEquals(2, fixture.debitAttempts.get());
        assertEquals(8800, fixture.wallet.get());
    }

    @Test void committedProcessingIsVisibleBeforeRemoteDebitAndSuccessSurvivesCallerRollback() {
        doAnswer(invocation -> {
            assertEquals(4, fixture.store.committed().getStatus(), "claim must commit before calling wallet");
            fixture.debitAttempts.incrementAndGet(); fixture.recordDebit((DeductMoneyDTO) invocation.getArgument(0)); return null;
        }).when(fixture.users).deductMoney(any());
        new TransactionTemplate(fixture.store).execute(status -> {
            fixture.first.tryPayOrderByBalance(form("secret")); status.setRollbackOnly(); return null;
        });
        assertEquals(3, fixture.store.committed().getStatus());
        assertNotNull(fixture.store.committed().getPaySuccessTime());
        assertThrows(CommonException.class, () -> fixture.second.tryPayOrderByBalance(form("secret")));
        assertEquals(1, fixture.debitAttempts.get());
    }

    @Test void claimCommitFailureNeverInvokesRemoteWallet() {
        fixture.store.failNextClaimCommit = true;
        assertThrows(RuntimeException.class, () -> fixture.first.tryPayOrderByBalance(form("secret")));
        assertEquals(0, fixture.debitAttempts.get());
        assertEquals(1, fixture.store.committed().getStatus());
    }

    @ParameterizedTest @ValueSource(ints = {4, 5})
    void preparingAnExistingClaimCannotResetItThroughAChannelChange(int status) {
        fixture.store.seedStatus(status);
        prepareTrade();
        assertThrows(CommonException.class, () -> fixture.first.applyPayOrder(apply()));
        assertEquals(status, fixture.store.committed().getStatus());
        assertEquals(0, fixture.debitAttempts.get());
    }

    @Test void aChannelResetUsingAStalePendingSnapshotCannotOverwriteAClaim() {
        prepareTrade(); fixture.beforeReset = () -> fixture.store.seedStatus(4);
        assertThrows(CommonException.class, () -> fixture.first.applyPayOrder(apply()));
        assertEquals(4, fixture.store.committed().getStatus());
    }

    @ParameterizedTest @ValueSource(ints = {2, 3, 4, 5, 6, 7, 8})
    void preparationRejectsBusinessOrdersThatAreNoLongerPayable(int status) {
        when(fixture.trades.queryOrderById(900L)).thenReturn(new MerchantOrderVO().setId(900L).setUserId(41L).setTotalFee(1200).setStatus(status));
        CommonException error = assertThrows(CommonException.class, () -> fixture.first.applyPayOrder(
                PayApplyDTO.builder().bizOrderNo(900L).amount(1200).payType(5).payChannelCode("balance").orderInfo("item").build()));
        assertEquals(409, error.getCode());
        assertEquals(1, fixture.store.committed().getStatus());
        assertEquals(0, fixture.debitAttempts.get());
        verify(fixture.mapper, never()).insert(any());
    }

    @Test void failureToPersistUnknownStillLeavesCommittedProcessingAndPreventsAnotherDebit() {
        fixture.failUnknownWrite = true;
        doAnswer(invocation -> { fixture.debitAttempts.incrementAndGet(); throw new IllegalStateException("remote outcome unknown"); })
                .when(fixture.users).deductMoney(any());
        assertThrows(CommonException.class, () -> fixture.first.tryPayOrderByBalance(form("secret")));
        assertEquals(4, fixture.store.committed().getStatus());
        assertThrows(CommonException.class, () -> fixture.second.tryPayOrderByBalance(form("secret")));
        assertEquals(1, fixture.debitAttempts.get());
    }

    @Test void failureToPersistSuccessAfterDebitNeverMakesThePaymentRetryable() {
        fixture.failSuccessWrite = true;
        assertThrows(CommonException.class, () -> fixture.first.tryPayOrderByBalance(form("secret")));
        assertEquals(5, fixture.store.committed().getStatus());
        assertThrows(CommonException.class, () -> fixture.second.tryPayOrderByBalance(form("secret")));
        assertEquals(1, fixture.debitAttempts.get());
        assertEquals(8800, fixture.wallet.get());
        verifyNoInteractions(fixture.messages);
    }

    @ParameterizedTest @ValueSource(ints = {4, 5})
    void aBuyerRetryCannotDebitOrOverrideTheReconciliationWorker(int status) {
        fixture.store.seedStatus(status);
        assertThrows(CommonException.class, () -> fixture.first.tryPayOrderByBalance(form("secret")));
        assertEquals(status, fixture.store.committed().getStatus());
        verifyNoInteractions(fixture.users, fixture.messages);
    }

    private void schedule(int previous) {
        var payment = fixture.store.committed().setStatus(5).setReconcileAttempts(previous);
        doReturn(java.util.List.of(payment)).when(fixture.mapper).dueBalancePayments();
        doReturn(1).when(fixture.mapper).claimEvidenceCheck(700L, previous);
        when(fixture.trades.balanceOrderEvidence(900L)).thenReturn(
                new MerchantOrderVO().setId(900L).setUserId(41L).setTotalFee(1200).setStatus(1));
    }

    @Test void confirmedUnrefundedDebitPublishesOnlyForWinningAttempt() {
        schedule(1);
        fixture.recordDebit(new DeductMoneyDTO("secret", 1200, 700L));
        fixture.walletEvidence.get().setRefundedAmount(0L);
        doReturn(0, 1).when(fixture.mapper).finishEvidenceCheck(
                eq(700L), eq(2), eq(3), eq("BALANCE_SUCCESS"), anyString(), eq(5001L));
        fixture.first.reconcileDueBalances();
        verifyNoInteractions(fixture.messages);
        fixture.first.reconcileDueBalances();
        verify(fixture.messages).sendMessageWithConfirm(MqConstants.PAY_DIRECT_EXCHANGE, MqConstants.PAY_SUCCESS_KEY, 900L, 3);
        verify(fixture.users, never()).deductMoney(any());
    }

    @Test void refundedDebitRemainsFencedForManualReview() {
        schedule(1);
        fixture.recordDebit(new DeductMoneyDTO("secret", 1200, 700L));
        fixture.walletEvidence.get().setRefundedAmount(100L);
        fixture.first.reconcileDueBalances();
        verify(fixture.mapper).finishEvidenceCheck(eq(700L), eq(2), eq(5), eq("BALANCE_CONFLICT"), anyString(), isNull());
        verifyNoInteractions(fixture.messages);
    }

    @ParameterizedTest @ValueSource(ints = {0, 5})
    void missingEvidenceRetriesUntilManualReview(int previous) {
        schedule(previous);
        fixture.first.reconcileDueBalances();
        verify(fixture.mapper).finishEvidenceCheck(eq(700L), eq(previous + 1), eq(5),
                eq(previous == 5 ? "BALANCE_MANUAL" : "BALANCE_RECHECK"), anyString(), isNull());
        verify(fixture.users, never()).deductMoney(any());
    }

    @Test void conflictingLedgerEvidenceKeepsUnknownPaymentFenced() {
        fixture.store.seedStatus(5);
        var conflict = new com.hmall.api.dto.WalletDebitEvidenceDTO();
        conflict.setOutcome("CONFLICT"); conflict.setUserId(41L); conflict.setPayOrderId(700L);
        conflict.setLedgerEntryId(7007L); conflict.setAmount(1199L); conflict.setDelta(-1199L);
        conflict.setBeforeBalance(10000L); conflict.setAfterBalance(8801L);
        when(fixture.users.queryDebitEvidence(700L, 41L, 1200)).thenReturn(conflict);

        CommonException result = assertThrows(CommonException.class,
                () -> fixture.first.tryPayOrderByBalance(form("secret")));

        assertEquals(409, result.getCode());
        assertEquals(5, fixture.store.committed().getStatus());
        assertEquals(0, fixture.debitAttempts.get());
    }

    @Test void messageDeliveryFailureKeepsSuccessCommittedAndDoesNotAllowRedebit() {
        doThrow(new IllegalStateException("broker unavailable")).when(fixture.messages)
                .sendMessageWithConfirm(anyString(), anyString(), any(), anyInt());
        fixture.first.tryPayOrderByBalance(form("secret"));
        assertEquals(3, fixture.store.committed().getStatus());
        assertThrows(CommonException.class, () -> fixture.second.tryPayOrderByBalance(form("secret")));
        assertEquals(1, fixture.debitAttempts.get());
        assertEquals(8800, fixture.wallet.get());
    }

    @ParameterizedTest @ValueSource(strings = {"用户密码错误", "扣款失败，余额不足！", "服务器内部异常", "余额不足但响应无法确认"})
    void messageWordsAloneCannotReleaseAnUnknownOutcome(String text) {
        doAnswer(invocation -> { fixture.debitAttempts.incrementAndGet(); throw new BizIllegalException(text); })
                .when(fixture.users).deductMoney(any());
        CommonException error = assertThrows(CommonException.class, () -> fixture.first.tryPayOrderByBalance(form("secret")));
        assertEquals(409, error.getCode());
        assertEquals(5, fixture.store.committed().getStatus());
        assertThrows(CommonException.class, () -> fixture.second.tryPayOrderByBalance(form("secret")));
        assertEquals(1, fixture.debitAttempts.get());
    }

    private void prepareTrade() { when(fixture.trades.queryOrderById(900L)).thenReturn(new MerchantOrderVO().setId(900L).setUserId(41L).setTotalFee(1200).setStatus(1)); }
    private PayApplyDTO apply() { return PayApplyDTO.builder().bizOrderNo(900L).amount(1200).payType(5).payChannelCode("different-channel").orderInfo("item").build(); }
    static BizIllegalException userRejection(String message) {
        Request request = Request.create(Request.HttpMethod.PUT, "http://user-service/users/money/deduct", Collections.emptyMap(), new byte[0], StandardCharsets.UTF_8, null);
        Response response = Response.builder().request(request).status(500).reason("Internal Server Error")
                .headers(Collections.emptyMap()).body("{\"code\":500,\"msg\":\"" + message + "\",\"data\":null}", StandardCharsets.UTF_8).build();
        return new BizIllegalException("用户服务不可用，扣款失败", FeignException.errorStatus("UserClient#deductMoney", response));
    }
}
