package com.hmall.trade.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.client.PayClient;
import com.hmall.api.client.UserClient;
import com.hmall.api.dto.PayOrderDTO;
import com.hmall.api.dto.WalletRefundDTO;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import com.hmall.common.exception.ForbiddenException;
import com.hmall.common.utils.UserContext;
import com.hmall.trade.controller.BuyerOrderDirectoryController;
import com.hmall.trade.domain.po.Order;
import com.hmall.trade.domain.po.OrderDetail;
import com.hmall.trade.mapper.OrderMapper;
import io.seata.core.context.RootContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static com.hmall.trade.service.ReturnCasePaymentReviewService.Decision.*;

class ReturnCaseMysqlTest {
    private TradeInventoryFixture fixture;
    private ReturnCaseService cases;
    private StorePackageService packages;
    private OrderReturnPaymentEvidence evidence;
    private ReturnReceiptTransactions receipts;
    private ReturnCasePaymentReviewService paymentReviews;
    private final PayOrderDTO payment = new PayOrderDTO();
    private final List<WalletRefundDTO> walletCalls = new ArrayList<>();
    private CommitState commitProof = CommitState.COMMITTED;
    private boolean rejectRefund;
    private static final String XA = "127.0.0.1:8091:11";
    private final Order order = new Order().setId(91L).setUserId(22L).setOrderType(1).setStatus(3)
            .setTotalFee(300).setDiscountAmount(0).setPostFee(800);

    @BeforeEach
    void setup() throws Exception {
        fixture = new TradeInventoryFixture();
        fixture.migrate();
        fixture.migrate("003_return_receipts.sql");
        fixture.migrate("036_order_support.sql");
        fixture.migrate("037_return_payment_basis.sql");
        fixture.migrate("038_order_return_cases.sql");
        fixture.migrate("039_return_case_receipts.sql");
        fixture.migrate("040_return_case_inventory.sql");
        fixture.migrate("041_return_case_inventory_review.sql");
        fixture.migrate("046_return_resolution.sql");
        fixture.jdbc.execute("CREATE TABLE `order` (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, total_fee INT NOT NULL,"
                + " status INT NOT NULL, user_deleted TINYINT NOT NULL DEFAULT 0, consign_time DATETIME, end_time DATETIME)");
        fixture.jdbc.execute("CREATE TABLE order_detail (id BIGINT PRIMARY KEY, order_id BIGINT NOT NULL,"
                + " merchant_id BIGINT NOT NULL, num INT NOT NULL, name VARCHAR(200), price INT)");
        fixture.migrate("025_store_packages.sql");
        fixture.jdbc.update("INSERT INTO `order` (id,user_id,total_fee,status) VALUES (91,22,300,3)");
        fixture.jdbc.update("INSERT INTO order_detail VALUES (51,91,7,2,'针织衫',75),(52,91,7,1,'外套',50),(53,91,8,1,'长裤',100)");
        fixture.jdbc.update("INSERT INTO order_store_package (id,order_id,merchant_id,status,paid_amount) "
                + "VALUES (13,91,7,3,200),(14,91,8,7,100)");
        payment.setId(63L);
        payment.setBizOrderNo(91L);
        payment.setBizUserId(22L);
        payment.setAmount(300);
        payment.setStatus(3);
        payment.setPayType(5);
        payment.setBalanceEvidence("CONFIRMED");
        payment.setLedgerEntryId(64L);
        var pay = (PayClient) Proxy.newProxyInstance(PayClient.class.getClassLoader(), new Class<?>[]{PayClient.class},
                (proxy, method, args) -> {
                    assertEquals("queryPayOrderByBizOrderNo", method.getName());
                    assertEquals(91L, args[0]);
                    return payment;
                });
        var mapper = (OrderMapper) Proxy.newProxyInstance(OrderMapper.class.getClassLoader(), new Class<?>[]{OrderMapper.class},
                (proxy, method, args) -> {
                    assertEquals("selectById", method.getName());
                    assertEquals(91L, args[0]);
                    return order;
                });
        var user = (UserClient) Proxy.newProxyInstance(UserClient.class.getClassLoader(), new Class<?>[]{UserClient.class},
                (proxy, method, args) -> {
                    assertEquals("refundMoney", method.getName());
                    walletCalls.add((WalletRefundDTO) args[0]);
                    if (rejectRefund) throw new IllegalStateException("wallet response lost");
                    return null;
                });
        var wallet = new WalletOrderRefundService(pay, user);
        evidence = new OrderReturnPaymentEvidence(fixture.jdbc, wallet);
        packages = new StorePackageService(wallet, null, fixture.jdbc, mapper, null);
        var receiptLedger = new ReturnReceiptLedger(fixture.jdbc, fixture.manager, xid -> commitProof);
        cases = new ReturnCaseService(fixture.jdbc, packages, evidence, receiptLedger);
        receipts = new ReturnReceiptTransactions(fixture.jdbc, packages, cases, evidence, wallet, receiptLedger);
        paymentReviews = new ReturnCasePaymentReviewService(fixture.jdbc, mapper, evidence, receiptLedger, actor -> actor == 70);
        UserContext.setUser(22L);
    }

    @AfterEach
    void cleanup() throws Exception {
        UserContext.removeUser();
        if (fixture != null) fixture.close();
    }

    @Test
    void platformRestoresOnlyReconciledHistoricalEvidenceAndReplaysOnce() {
        long id = open("historic-1", Map.of(51L, 1)).getId();
        assertThrows(ForbiddenException.class, () -> paymentReviews.list(0, false));
        UserContext.setUser(70L);
        assertEquals(id, paymentReviews.list(0, false).getReviews().get(0).getCaseId());
        payment.setBalanceEvidence("UNKNOWN");
        assertThrows(CheckoutException.class, () -> resolve(id, RESUME, "请核对扣款"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM order_return_payment_basis"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM order_return_payment_line"));
        payment.setBalanceEvidence("CONFIRMED");
        fixture.jdbc.update("UPDATE order_detail SET price=99 WHERE id=53");
        assertThrows(CheckoutException.class, () -> resolve(id, RESUME, "分摊冲突"));
        fixture.jdbc.update("UPDATE order_detail SET price=100 WHERE id=53");
        resolve(id, RESUME, "核对完成");
        resolve(id, RESUME, "核对完成");
        assertThrows(CheckoutException.class, () -> resolve(id, CLOSE, "冲突处理"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM order_return_case_resolution"));
        assertEquals(64, fixture.count("SELECT payment_ledger_id FROM order_return_case_resolution"));
        assertEquals(300, fixture.count("SELECT SUM(goods_paid_minor) FROM order_return_payment_line"));
        assertTrue(paymentReviews.list(0, false).getReviews().isEmpty());
        assertEquals(70L, paymentReviews.list(0, true).getReviews().get(0).getActorId().longValue());
        UserContext.setUser(7L);
        assertEquals("PENDING_APPROVAL", cases.list(91, 13, true).get(0).getStatus());
        assertEquals("AWAITING_WAYBILL", fixture.tx.execute(s -> cases.decide(91L, 13L, id, 2, true)).getStatus());
        assertTrue(walletCalls.isEmpty());
    }

    @Test
    void manualBasisCanOnlyBeFilledWhenOriginalLinesAndAllPackagesAgree() {
        capture();
        fixture.jdbc.update("UPDATE order_return_payment_basis SET allocation_status='MANUAL_REVIEW'");
        fixture.jdbc.update("UPDATE order_return_payment_line SET goods_paid_minor=NULL");
        long id = open("historic-2", Map.of(51L, 1)).getId();
        UserContext.setUser(70L);
        fixture.jdbc.update("UPDATE order_store_package SET paid_amount=99 WHERE id=14");
        assertThrows(CheckoutException.class, () -> resolve(id, RESUME, "包裹冲突"));
        fixture.jdbc.update("UPDATE order_store_package SET paid_amount=100 WHERE id=14");
        resolve(id, RESUME, "凭证一致");
        assertEquals(3, fixture.count("SELECT COUNT(*) FROM order_return_payment_line WHERE goods_paid_minor=gross_minor"));
        assertTrue(walletCalls.isEmpty());
    }

    @Test
    void missingCouponScopeRequiresExplicitClosureAndDoesNotBlockNewApplications() {
        order.setCouponId(55L);
        long id = open("historic-3", Map.of(51L, 1)).getId();
        UserContext.setUser(70L);
        assertThrows(CheckoutException.class, () -> resolve(id, RESUME, "不能推断券范围"));
        assertThrows(IllegalArgumentException.class, () -> resolve(id, CLOSE, "  "));
        resolve(id, CLOSE, "无法核实支付明细");
        resolve(id, CLOSE, "无法核实支付明细");
        UserContext.setUser(22L);
        var closed = cases.overview(91, 13, false).getCases().get(0);
        assertEquals("REJECTED", closed.getStatus());
        assertEquals("无法核实支付明细", closed.getClosureNote());
        long reopened = open("historic-4", Map.of(51L, 1)).getId();
        fixture.tx.execute(s -> cases.withdraw(91L, 13L, reopened, 1));
        UserContext.setUser(70L);
        assertThrows(CheckoutException.class, () -> resolve(reopened, CLOSE, "已撤回"));
        assertTrue(walletCalls.isEmpty());
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM order_return_payment_basis"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM order_return_case_resolution"));
    }

    private void resolve(long id, ReturnCasePaymentReviewService.Decision decision, String note) {
        fixture.tx.executeWithoutResult(status -> paymentReviews.resolve(id, 1, decision, note));
    }

    @Test
    void matchingConcurrentPlatformRequestsWriteOneResolution() throws Exception {
        long caseId = open("concurrent-review", Map.of(51L, 1)).getId();
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(2);
        Callable<Void> close = () -> {
            UserContext.setUser(70L);
            try {
                ready.countDown();
                assertTrue(start.await(3, TimeUnit.SECONDS));
                resolve(caseId, CLOSE, "无法取得有效凭证");
                return null;
            } finally { UserContext.removeUser(); }
        };
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(close);
            var second = executor.submit(close);
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            start.countDown();
            first.get(6, TimeUnit.SECONDS);
            second.get(6, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(6, TimeUnit.SECONDS));
        }
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM order_return_case_resolution"));
        assertEquals(2, fixture.count("SELECT version FROM order_return_case"));
        assertTrue(walletCalls.isEmpty());
    }

    @Test
    void receiptCursorsPreserveBuyerAndMerchantScopeAndCommitVerification() {
        long caseId = readyForReceipt(Map.of(51L, 1));
        for (int id = 100; id <= 120; id++) {
            fixture.jdbc.update("INSERT INTO order_return_case_receipt (id,order_id,package_id,case_id,merchant_id,"
                            + "request_key,case_version,payment_ledger_id,goods_minor,freight_minor,state) "
                            + "VALUES (?,91,13,?,7,?,3,64,75,0,'PENDING')", id, caseId, "page-" + id);
        }
        assertTrue(receipts.merchantHistory(91, 13).isTruncated());
        var end = receipts.merchantHistory(91, 13, 101L);
        assertFalse(end.isTruncated());
        assertEquals(1, end.getBatches().size());
        assertEquals(100L, end.getBatches().get(0).getReceipt().getId());
        UserContext.setUser(22L);
        assertTrue(receipts.buyerHistory(91, 13).isTruncated());
        var last = receipts.buyerHistory(91, 13, 101L);
        assertFalse(last.isTruncated());
        assertEquals(1, last.getBatches().size());
        assertEquals(100L, last.getBatches().get(0).getReceiptId());
        assertNull(last.getBatches().get(0).getRefundedMinor());
        assertTrue(receipts.buyerHistory(91, 14, 101L).getBatches().isEmpty());
        assertThrows(ForbiddenException.class, () -> receipts.merchantHistory(91, 13, 101L));
    }

    @Test
    void buyerRequestsOwnLinesAndMerchantApprovalWaitsForWaybillWithoutRefund() {
        capture();
        var opened = open("buyer-return-1", Map.of(51L, 1));
        assertEquals("PENDING_APPROVAL", opened.getStatus());
        assertEquals(opened.getId(), open("buyer-return-1", Map.of(51L, 1)).getId());
        assertThrows(CheckoutException.class, () -> open("buyer-return-1", Map.of(51L, 2)));
        assertThrows(CheckoutException.class, () -> open("buyer-return-2", Map.of(51L, 1)));
        UserContext.setUser(8L);
        assertThrows(ForbiddenException.class, () -> fixture.tx.execute(status ->
                cases.decide(91L, 13L, opened.getId(), 1L, true)));
        UserContext.setUser(7L);
        var approved = fixture.tx.execute(status -> cases.decide(91L, 13L, opened.getId(), 1L, true));
        assertEquals("AWAITING_WAYBILL", approved.getStatus());
        assertEquals(0, fixture.count("SELECT refunded_amount FROM order_store_package WHERE id=13"));
        UserContext.setUser(22L);
        var shipped = fixture.tx.execute(status ->
                cases.waybill(91L, 13L, opened.getId(), 2L, "承运商", "QA255"));
        assertEquals("AWAITING_RECEIPT", shipped.getStatus());
        assertThrows(CheckoutException.class, () -> fixture.tx.execute(status ->
                cases.waybill(91L, 13L, opened.getId(), 2L, "承运商", "QA556")));
        var corrected = fixture.tx.execute(status ->
                cases.waybill(91L, 13L, opened.getId(), 3L, "承运商", "QA556"));
        assertEquals("QA556", corrected.getTrackingNumber());
        var withdrawn = fixture.tx.execute(status -> cases.withdraw(91L, 13L, opened.getId(), 4L));
        assertEquals("CANCELLED", withdrawn.getStatus());
        assertEquals(0, fixture.count("SELECT refunded_amount FROM order_store_package WHERE id=13"));
    }

    @Test
    void requiresOwnershipAndValidQuantitiesAndRoutesMissingEvidenceToReview() {
        assertThrows(CheckoutException.class, () -> open("buyer-return-1", Map.of(53L, 1)));
        assertThrows(CheckoutException.class, () -> open("buyer-return-1", Map.of(51L, 3)));
        UserContext.setUser(99L);
        assertThrows(ForbiddenException.class, () -> open("buyer-return-1", Map.of(51L, 1)));
        UserContext.setUser(22L);
        assertThrows(CheckoutException.class, () -> fixture.tx.execute(status ->
                cases.open(91L, 14L, "buyer-return-2", "尺码不合适", Map.of(53L, 1))));
        var opened = open("buyer-return-1", Map.of(51L, 1));
        assertEquals("NEEDS_REVIEW", opened.getStatus());
        UserContext.setUser(7L);
        assertThrows(CheckoutException.class, () -> fixture.tx.execute(status ->
                cases.decide(91L, 13L, opened.getId(), 1L, true)));
    }

    @Test
    void packageWithActiveNewCaseRejectsLegacyReturnUnderTheSameLocks() {
        var required = assertThrows(CheckoutException.class, () -> fixture.tx.executeWithoutResult(status ->
                packages.change(91L, 13L, false, "return", null)));
        assertEquals("RETURN_CASE_REQUIRED", required.getErrorCode());
        capture();
        var opened = open("buyer-return-1", Map.of(51L, 1));
        assertEquals("PENDING_APPROVAL", opened.getStatus());
        assertThrows(CheckoutException.class, () -> fixture.tx.executeWithoutResult(status ->
                packages.buyerAftersales(91L, 13L, "return", 3)));
        assertEquals(0, fixture.count("SELECT refunded_amount FROM order_store_package WHERE id=13"));
        fixture.tx.executeWithoutResult(status -> packages.buyerAftersales(91L, 14L, "cancel-return", 7));
        assertEquals(3, fixture.count("SELECT status FROM order_store_package WHERE id=14"));
    }

    @Test
    void concurrentResubmissionCreatesOneCaseAndPreservesScopedReads() throws Exception {
        capture();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        Callable<Long> submit = () -> {
            UserContext.setUser(22L);
            try {
                ready.countDown();
                assertTrue(start.await(3, TimeUnit.SECONDS));
                return open("buyer-return-1", Map.of(51L, 1)).getId();
            } finally {
                UserContext.removeUser();
            }
        };
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(submit);
            var second = executor.submit(submit);
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(first.get(6, TimeUnit.SECONDS), second.get(6, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(6, TimeUnit.SECONDS));
        }
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM order_return_case"));
        assertEquals(1, cases.list(91L, 13L, false).size());
        UserContext.setUser(7L);
        assertEquals(1, cases.list(91L, 13L, true).size());
        assertThrows(ForbiddenException.class, () -> cases.list(91L, 14L, true));
        UserContext.setUser(22L);
        order.setUserDeleted(1);
        assertThrows(ForbiddenException.class, () -> cases.list(91L, 13L, false));
    }

    @Test
    void actualPartialReceiptsRefundOnlyTheirGoodsAndResubmissionNeverCallsWalletAgain() {
        long caseId = readyForReceipt(Map.of(51L, 2, 52L, 1));
        var first = reserve(caseId, 3, "receipt-piece-1", Map.of(51L, 1));
        assertTrue(first.isCreated());
        assertEquals("PENDING", first.getReceipt().getStatus());
        assertEquals(0, walletCalls.size());
        var retry = reserve(caseId, 3, "receipt-piece-1", Map.of(51L, 1));
        assertFalse(retry.isCreated());
        assertEquals(first.getReceipt().getId(), retry.getReceipt().getId());
        assertThrows(CheckoutException.class, () -> reserve(caseId, 3, "receipt-piece-1", Map.of(51L, 2)));
        assertThrows(CheckoutException.class, () -> reserve(caseId, 3, "different-pending", Map.of(51L, 1)));
        settle(caseId, first.getReceipt().getId());
        assertEquals("SETTLED", receipts.status(91L, 13L, caseId, "receipt-piece-1").getStatus());
        assertEquals(75, fixture.count("SELECT refunded_amount FROM order_store_package WHERE id=13"));
        assertEquals("PARTIALLY_RECEIVED", cases.list(91L, 13L, true).get(0).getStatus());
        assertEquals(75, walletCalls.get(0).getAmount());
        assertEquals(63L, walletCalls.get(0).getPayOrderId());
        assertEquals(22L, walletCalls.get(0).getUserId());
        assertFalse(reserve(caseId, 3, "receipt-piece-1", Map.of(51L, 1)).isCreated());
        assertEquals(1, walletCalls.size());
        UserContext.setUser(22L);
        assertThrows(CheckoutException.class, () ->
                fixture.tx.execute(status -> cases.withdraw(91L, 13L, caseId, 4)));
        UserContext.setUser(7L);
        assertThrows(CheckoutException.class, () -> reserve(caseId, 4, "receipt-extra-1", Map.of(51L, 2)));
        var last = reserve(caseId, 4, "receipt-piece-2", Map.of(51L, 1, 52L, 1));
        settle(caseId, last.getReceipt().getId());
        assertEquals(125, walletCalls.get(1).getAmount());
        assertNotEquals(walletCalls.get(0).getRefundKey(), walletCalls.get(1).getRefundKey());
        assertEquals(200, fixture.count("SELECT refunded_amount FROM order_store_package WHERE id=13"));
        assertEquals(0, fixture.count("SELECT SUM(freight_minor) FROM order_return_case_receipt"));
        assertEquals(5, fixture.count("SELECT status FROM order_store_package WHERE id=13"));
        assertEquals(7, fixture.count("SELECT status FROM order_store_package WHERE id=14"));
        assertEquals("COMPLETED", cases.list(91L, 13L, true).get(0).getStatus());
    }

    @Test
    void lostWalletResponseLeavesOriginalReceiptPendingWithoutAnotherWalletCall() {
        long caseId = readyForReceipt(Map.of(51L, 1));
        var pending = reserve(caseId, 3, "receipt-piece-1", Map.of(51L, 1));
        rejectRefund = true;
        assertThrows(IllegalStateException.class, () -> settle(caseId, pending.getReceipt().getId()));
        assertEquals("PENDING", receipts.status(91L, 13L, caseId, "receipt-piece-1").getStatus());
        assertFalse(reserve(caseId, 3, "receipt-piece-1", Map.of(51L, 1)).isCreated());
        assertEquals(1, walletCalls.size());
        assertEquals(0, fixture.count("SELECT refunded_amount FROM order_store_package WHERE id=13"));
        assertEquals(0, fixture.count("SELECT received_quantity FROM order_return_case_line WHERE order_detail_id=51"));
        UserContext.setUser(22L);
        assertThrows(CheckoutException.class, () ->
                fixture.tx.execute(status -> cases.waybill(91L, 13L, caseId, 3, "承运商", "CHANGED")));
        UserContext.setUser(7L);
        commitProof = CommitState.ROLLED_BACK;
        assertEquals("ROLLED_BACK", receipts.status(91L, 13L, caseId, "receipt-piece-1").getStatus());
        assertThrows(CheckoutException.class, () -> settle(caseId, pending.getReceipt().getId()));
        assertEquals(1, walletCalls.size());
    }

    @Test
    void appliedDatabaseStateIsNotTreatedAsRefundedBeforePositiveCommitProof() {
        long caseId = readyForReceipt(Map.of(51L, 1));
        var pending = reserve(caseId, 3, "receipt-piece-1", Map.of(51L, 1));
        settle(caseId, pending.getReceipt().getId());
        commitProof = CommitState.UNKNOWN;
        var pendingBatch = receipts.merchantHistory(91L, 13L).getBatches().get(0);
        assertEquals(caseId, pendingBatch.getCaseId());
        assertEquals("receipt-piece-1", pendingBatch.getRequestKey());
        assertEquals("PENDING", pendingBatch.getReceipt().getStatus());
        assertEquals("WAITING", pendingBatch.getInventoryStatus());
        assertNull(pendingBatch.getReceipt().getRefundedMinor());
        assertEquals("PENDING", receipts.status(91L, 13L, caseId, "receipt-piece-1").getStatus());
        assertFalse(reserve(caseId, 3, "receipt-piece-1", Map.of(51L, 1)).isCreated());
        assertThrows(CheckoutException.class, () -> cases.list(91L, 13L, true));
        assertEquals(1, walletCalls.size());
        commitProof = CommitState.COMMITTED;
        fixture.jdbc.update("INSERT INTO order_return_case_inventory(receipt_id,state,reason_code) VALUES (?,'NEEDS_REVIEW','ORIGINAL_SKU_MISSING')",
                pending.getReceipt().getId());
        var settledBatch = receipts.merchantHistory(91L, 13L).getBatches().get(0);
        assertEquals("NEEDS_REVIEW", settledBatch.getInventoryStatus());
        assertEquals(75L, settledBatch.getReceipt().getRefundedMinor().longValue());
        assertEquals("SETTLED", receipts.status(91L, 13L, caseId, "receipt-piece-1").getStatus());
        assertEquals("COMPLETED", cases.list(91L, 13L, true).get(0).getStatus());
        assertEquals(3, fixture.count("SELECT status FROM order_store_package WHERE id=13"));
        UserContext.setUser(8L);
        assertThrows(ForbiddenException.class, () -> receipts.merchantHistory(91L, 13L));
    }

    @Test
    void buyerLookupFindsOwnedCaseOutsidePackageListCap() throws Exception {
        for (long caseId = 100; caseId <= 110; caseId++) {
            fixture.jdbc.update("INSERT INTO order_return_case "
                    + "(id,order_id,package_id,buyer_id,merchant_id,request_key,reason,status) "
                    + "VALUES (?,91,13,22,7,?,'退货原因','CANCELLED')", caseId, "lookup-" + caseId);
            fixture.jdbc.update("INSERT INTO order_return_case_line (case_id,order_detail_id,requested_quantity) VALUES (?,51,1)", caseId);
        }
        var overview = cases.overview(91L, 13L, false);
        assertTrue(overview.isTruncated());
        assertEquals(10, overview.getCases().size());
        assertTrue(overview.getCases().stream().noneMatch(view -> view.getId() == 100L));
        var older = cases.overview(91L, 13L, false, 101L);
        assertFalse(older.isTruncated());
        assertEquals(1, older.getCases().size());
        assertEquals(100L, older.getCases().get(0).getId());
        UserContext.setUser(7L);
        assertEquals(100L, cases.overview(91L, 13L, true, 101L).getCases().get(0).getId());
        UserContext.setUser(22L);

        var detail = cases.buyerDetail(100L);
        assertEquals(91L, detail.getOrderId());
        assertEquals(13L, detail.getPackageId());
        assertEquals(100L, detail.getReturnCase().getId());
        assertEquals("CANCELLED", detail.getReturnCase().getStatus());
        assertTrue(detail.getRefunds().getBatches().isEmpty());
        assertTrue(walletCalls.isEmpty());

        var directory = new BuyerOrderDirectoryController(fixture.jdbc, null, null, cases);
        var json = new ObjectMapper();
        assertTrue(BuyerOrderDirectoryController.class.getMethod("list", com.fasterxml.jackson.databind.JsonNode.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class).readOnly());
        fixture.jdbc.update("UPDATE order_return_case SET status='REJECTED' WHERE id=110");
        var firstPage = json.valueToTree(directory.list(json.readTree("{\"return_page\":1,\"status\":\"all\"}")));
        assertTrue(firstPage.path("has_more").booleanValue());
        assertEquals(10, firstPage.path("return_cases").size());
        assertEquals("110", firstPage.path("return_cases").get(0).path("case_id").textValue());
        assertEquals("101", firstPage.path("return_cases").get(9).path("case_id").textValue());
        var nextPage = json.valueToTree(directory.list(json.readTree("{\"return_page\":2,\"status\":\"all\"}")));
        assertFalse(nextPage.path("has_more").booleanValue());
        assertEquals(1, nextPage.path("return_cases").size());
        var oldest = nextPage.path("return_cases").get(0);
        assertEquals("100", oldest.path("case_id").textValue());
        assertEquals("91", oldest.path("order_id").textValue());
        assertEquals("13", oldest.path("package_id").textValue());
        assertFalse(oldest.has("reason") || oldest.has("refunded_minor") || oldest.has("buyer_id"));
        var filtered = json.valueToTree(directory.list(json.readTree("{\"return_page\":1,\"status\":\"CANCELLED\"}")));
        assertFalse(filtered.path("has_more").booleanValue());
        assertEquals("109", filtered.path("return_cases").get(0).path("case_id").textValue());
        assertEquals("100", filtered.path("return_cases").get(9).path("case_id").textValue());
        for (String invalid : List.of("{\"return_page\":0,\"status\":\"all\"}",
                "{\"return_page\":1001,\"status\":\"all\"}", "{\"return_page\":1,\"status\":\"SETTLED\"}",
                "{\"return_page\":1,\"status\":\"all\",\"buyer_id\":\"22\"}",
                "{\"return_page\":1,\"return_case_id\":\"100\"}")) {
            assertThrows(ResponseStatusException.class, () -> directory.list(json.readTree(invalid)));
        }
        var result = json.valueToTree(directory.list(json.readTree("{\"return_case_id\":\"100\"}")));
        assertEquals("91", result.path("return_detail").path("order_id").textValue());
        assertEquals("13", result.path("return_detail").path("package_id").textValue());
        assertEquals("100", result.path("return_detail").path("return_case").path("case_id").textValue());
        assertThrows(ResponseStatusException.class,
                () -> directory.list(json.readTree("{\"return_case_id\":\"100\",\"package_id\":\"14\"}")));
        UserContext.setUser(7L);
        assertEquals(List.of(), cases.buyerPage(1, "all").get("return_cases"));
        var hidden = directory.list(json.readTree("{\"return_case_id\":\"100\"}"));
        assertEquals(directory.list(json.readTree("{\"return_case_id\":\"999\"}")), hidden);
        assertTrue(hidden.containsKey("return_detail"));
        assertNull(hidden.get("return_detail"));
    }

    @Test
    void buyerLookupHidesForeignMissingAndInconsistentCaseBindings() {
        long caseId = open("lookup-identity", Map.of(51L, 1)).getId();
        assertNull(cases.buyerDetail(Long.MAX_VALUE));
        UserContext.setUser(7L);
        assertNull(cases.buyerDetail(caseId));
        UserContext.setUser(22L);
        fixture.jdbc.update("UPDATE order_return_case SET buyer_id=23 WHERE id=?", caseId);
        assertNull(cases.buyerDetail(caseId));
        assertEquals(List.of(), cases.buyerPage(1, "all").get("return_cases"));
        fixture.jdbc.update("UPDATE order_return_case SET buyer_id=22,package_id=14 WHERE id=?", caseId);
        assertNull(cases.buyerDetail(caseId));
        assertEquals(List.of(), cases.buyerPage(1, "all").get("return_cases"));
        fixture.jdbc.update("UPDATE order_return_case SET package_id=13 WHERE id=?", caseId);
        fixture.jdbc.update("UPDATE `order` SET user_deleted=1 WHERE id=91");
        assertNull(cases.buyerDetail(caseId));
        assertEquals(List.of(), cases.buyerPage(1, "all").get("return_cases"));
        UserContext.removeUser();
        assertThrows(ForbiddenException.class, () -> cases.buyerDetail(caseId));
        assertThrows(ForbiddenException.class, () -> cases.buyerPage(1, "all"));
    }

    @Test
    void buyerRefundHistoryIsScopedAndHidesUnconfirmedAmountsEvenAfterLocalSettlement() {
        long caseId = readyForReceipt(Map.of(51L, 1));
        long receiptId = reserve(caseId, 3, "buyer-refund-history", Map.of(51L, 1)).getReceipt().getId();
        settle(caseId, receiptId);
        commitProof = CommitState.UNKNOWN;

        UserContext.setUser(22L);
        var history = receipts.buyerHistory(91L, 13L);
        assertFalse(history.isTruncated());
        var batch = history.getBatches().get(0);
        assertEquals(caseId, batch.getCaseId());
        assertEquals(receiptId, batch.getReceiptId());
        assertEquals("PENDING", batch.getStatus());
        assertNull(batch.getRefundedMinor());
        assertTrue(receipts.buyerHistory(91L, 14L).getBatches().isEmpty());
        var pendingDetail = cases.buyerDetail(caseId);
        assertNull(pendingDetail.getReturnCase());
        assertEquals("PENDING", pendingDetail.getRefunds().getBatches().get(0).getStatus());
        assertNull(pendingDetail.getRefunds().getBatches().get(0).getRefundedMinor());

        commitProof = CommitState.COMMITTED;
        var settled = receipts.buyerHistory(91L, 13L).getBatches().get(0);
        assertEquals("SETTLED", settled.getStatus());
        assertEquals(75L, settled.getRefundedMinor().longValue());
        assertEquals("COMPLETED", cases.buyerDetail(caseId).getReturnCase().getStatus());
        var next = open("lookup-next-case", Map.of(51L, 1));
        assertTrue(cases.buyerDetail(next.getId()).getRefunds().getBatches().isEmpty());
        var ledger = new ReturnReceiptLedger(fixture.jdbc, fixture.manager, xid -> commitProof);
        assertTrue(ledger.pendingBuyerPackages(91L, 22L, List.of(13L, 14L)).isEmpty());
        commitProof = CommitState.UNKNOWN;
        assertEquals(Set.of(13L), ledger.pendingBuyerPackages(91L, 22L, List.of(13L, 14L)));
        assertTrue(ledger.pendingBuyerPackages(91L, 7L, List.of(13L)).isEmpty());
        assertEquals(1, walletCalls.size());
        UserContext.setUser(7L);
        assertThrows(ForbiddenException.class, () -> receipts.buyerHistory(91L, 13L));
    }

    @Test
    void merchantExplainsMissingSkuAndOnlyActiveAdminCanCloseWithoutFinancialOrStockWrites() throws Exception {
        long caseId = readyForReceipt(Map.of(51L, 1));
        long batchId = reserve(caseId, 3, "receipt-review-1", Map.of(51L, 1)).getReceipt().getId();
        settle(caseId, batchId);
        fixture.jdbc.update("INSERT INTO order_return_case_inventory(receipt_id,state,reason_code) "
                + "VALUES (?,'NEEDS_REVIEW','MISSING_ORIGINAL_SKU_DEDUCTION')", batchId);
        var reviews = new ReturnCaseInventoryReviewService(fixture.jdbc, packages, xid -> commitProof, actor -> actor == 70);
        UserContext.setUser(70L);
        assertTrue(reviews.list(0, false).getRows().isEmpty());
        assertThrows(CheckoutException.class, () -> fixture.tx.executeWithoutResult(status -> reviews.close(batchId, "无可靠原始凭证")));
        UserContext.setUser(8L);
        assertThrows(ForbiddenException.class, () -> fixture.tx.executeWithoutResult(status ->
                reviews.explain(91L, 13L, batchId, "查不到原始 SKU 扣减凭证")));
        UserContext.setUser(7L);
        assertThrows(ForbiddenException.class, () -> fixture.tx.executeWithoutResult(status -> reviews.close(batchId, "无可靠原始凭证")));
        commitProof = CommitState.UNKNOWN;
        assertThrows(CheckoutException.class, () -> fixture.tx.executeWithoutResult(status ->
                reviews.explain(91L, 13L, batchId, "查不到原始 SKU 扣减凭证")));
        commitProof = CommitState.COMMITTED;
        for (int attempt = 0; attempt < 2; attempt++) {
            fixture.tx.executeWithoutResult(status -> reviews.explain(91L, 13L, batchId, "查不到原始 SKU 扣减凭证"));
        }
        assertEquals("AWAITING_PLATFORM", receipts.merchantHistory(91L, 13L).getBatches().get(0).getReviewState());
        UserContext.setUser(70L);
        assertEquals(batchId, reviews.list(0, false).getRows().get(0).getReceiptId());
        assertTrue(reviews.list(batchId, false).getRows().isEmpty());
        for (int attempt = 0; attempt < 2; attempt++) {
            fixture.tx.executeWithoutResult(status -> reviews.close(batchId, "无可靠原始凭证"));
        }
        assertTrue(reviews.list(0, false).getRows().isEmpty());
        assertEquals(70L, reviews.list(0, true).getRows().get(0).getClosedBy().longValue());
        UserContext.setUser(7L);
        var history = receipts.merchantHistory(91L, 13L).getBatches().get(0);
        assertEquals("CLOSED_NO_RESTOCK", history.getInventoryStatus());
        assertEquals("无可靠原始凭证", history.getClosureNote());
        assertThrows(CheckoutException.class, () -> fixture.tx.executeWithoutResult(status ->
                reviews.explain(91L, 13L, batchId, "不能修改归档说明")));
        assertEquals(1, walletCalls.size());
        assertEquals(75, fixture.count("SELECT refunded_amount FROM order_store_package WHERE id=13"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
        assertEquals(2, fixture.count("SELECT COUNT(*) FROM order_return_case_inventory_audit"));
        assertEquals(70, fixture.count("SELECT actor_id FROM order_return_case_inventory_audit WHERE action='NO_RESTOCK'"));
    }

    private long readyForReceipt(Map<Long, Integer> quantities) {
        capture();
        long id = open("buyer-return-1", quantities).getId();
        UserContext.setUser(7L);
        assertThrows(CheckoutException.class, () -> reserve(id, 1, "too-early-01", quantities));
        fixture.tx.execute(status -> cases.decide(91L, 13L, id, 1, true));
        UserContext.setUser(22L);
        fixture.tx.execute(status -> cases.waybill(91L, 13L, id, 2, "承运商", "QA111"));
        UserContext.setUser(7L);
        return id;
    }

    private ReturnReceiptTransactions.Claim reserve(long caseId, long version, String key, Map<Long, Integer> quantities) {
        return fixture.tx.execute(status -> receipts.reserve(91L, 13L, caseId, version, key, quantities));
    }

    private void settle(long caseId, long id) {
        RootContext.bind(XA);
        try {
            fixture.tx.executeWithoutResult(status -> receipts.settle(91L, 13L, caseId, id));
        } finally {
            RootContext.unbind();
        }
    }

    private ReturnCaseService.CaseView open(String key, Map<Long, Integer> lines) {
        return fixture.tx.execute(status -> cases.open(91L, 13L, key, "尺码不合适", lines));
    }

    private void capture() {
        fixture.tx.executeWithoutResult(status -> evidence.captureCheckout(order, List.of(
                new OrderDetail().setId(51L).setOrderId(91L).setItemId(1L).setMerchantId(7L).setPrice(75).setNum(2),
                new OrderDetail().setId(52L).setOrderId(91L).setItemId(2L).setMerchantId(7L).setPrice(50).setNum(1),
                new OrderDetail().setId(53L).setOrderId(91L).setItemId(3L).setMerchantId(8L).setPrice(100).setNum(1)),
                Set.of()));
    }
}
