package com.hmall.trade.service;

import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import com.hmall.api.dto.InventoryCommandResultDTO;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.seata.core.context.RootContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ReturnCaseInventoryMysqlTest {
    private TradeInventoryFixture fixture;
    private InventoryRecoveryService recovery;
    private ReturnCaseInventoryReconciler returns;
    private final List<InventoryCommandDTO> commands = new ArrayList<>();
    private CommitState checkoutProof = CommitState.COMMITTED;
    private CommitState receiptProof = CommitState.COMMITTED;
    private static final String CHECKOUT_XID = "test-checkout-proof";
    private static final String RECEIPT_XID = "test-receipt-proof";

    @BeforeEach
    void setup() throws Exception {
        fixture = new TradeInventoryFixture();
        fixture.migrate();
        fixture.migrate("003_return_receipts.sql");
        fixture.migrate("025_store_packages.sql");
        fixture.migrate("038_order_return_cases.sql");
        fixture.migrate("039_return_case_receipts.sql");
        fixture.migrate("040_return_case_inventory.sql");
        fixture.jdbc.execute("CREATE TABLE `order` (id BIGINT PRIMARY KEY,inventory_mode VARCHAR(16))");
        fixture.jdbc.execute("CREATE TABLE order_detail (id BIGINT PRIMARY KEY,order_id BIGINT,merchant_id BIGINT,item_id BIGINT,sku_id BIGINT,num INT)");
        fixture.jdbc.update("INSERT INTO `order` VALUES (91,'SKU')");
        fixture.jdbc.update("INSERT INTO order_detail VALUES (51,91,7,21,101,2),(52,91,8,22,102,1)");
        fixture.jdbc.update("INSERT INTO order_store_package(id,order_id,merchant_id,status,paid_amount,refunded_amount) "
                + "VALUES (13,91,7,3,150,75),(14,91,8,3,100,0)");
        fixture.jdbc.update("INSERT INTO order_return_case (id,order_id,package_id,buyer_id,merchant_id,request_key,reason,status) "
                + "VALUES (40,91,13,22,7,'qa-return','部分退货','PARTIALLY_RECEIVED')");
        var items = (ItemClient) Proxy.newProxyInstance(ItemClient.class.getClassLoader(), new Class<?>[]{ItemClient.class},
                (proxy, method, arguments) -> {
                    assertEquals("executeInventory", method.getName());
                    commands.add((InventoryCommandDTO) arguments[0]);
                    var result = new InventoryCommandResultDTO();
                    result.setOperationId(88L);
                    result.setStatus("SUCCEEDED");
                    return result;
                });
        recovery = new InventoryRecoveryService(fixture.jdbc, fixture.manager, items, xid ->
                CHECKOUT_XID.equals(xid) ? checkoutProof : RECEIPT_XID.equals(xid) ? receiptProof : CommitState.UNKNOWN);
        returns = new ReturnCaseInventoryReconciler(fixture.jdbc, fixture.manager, recovery);
        var deduction = new InventoryCommandDTO();
        deduction.setOperationKey("order:91");
        deduction.setOperationType("DEDUCT");
        deduction.setLines(List.of(line(21, 101, 2), line(22, 102, 1)));
        RootContext.bind(CHECKOUT_XID);
        try {
            fixture.tx.executeWithoutResult(status -> recovery.recordDeduction(91L, deduction));
        } finally {
            RootContext.unbind();
        }
    }

    @AfterEach
    void cleanup() throws Exception {
        if (fixture != null) fixture.close();
    }

    @Test
    void receiptAndOriginalDeductionNeedIndependentCommitProofsBeforeQueueingOneActualUnit() throws Exception {
        settled(71, 51, 1);
        receiptProof = CommitState.UNKNOWN;
        checkoutProof = CommitState.PENDING;
        assertEquals(0, returns.reconcilePending(10));
        receiptProof = CommitState.COMMITTED;
        assertEquals(0, returns.reconcilePending(10));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
        checkoutProof = CommitState.COMMITTED;
        assertEquals(1, returns.reconcilePending(10));
        assertEquals(0, returns.reconcilePending(10));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM order_return_case_inventory WHERE receipt_id=71 AND state='QUEUED'"));
        assertEquals(1, fixture.count("SELECT SUM(quantity) FROM inventory_return_receipt_line"));
        String payload = fixture.jdbc.queryForObject("SELECT payload FROM inventory_recovery_task", String.class);
        var restore = new ObjectMapper().readValue(payload, InventoryCommandDTO.class);
        assertEquals("order:91", restore.getOriginalOperationKey());
        assertEquals("91:101", restore.getLines().get(0).getOrderLineRef());
        assertEquals(101L, restore.getLines().get(0).getSkuId());
        assertEquals(1, restore.getLines().get(0).getNum());
        assertEquals(0, commands.size());
        assertEquals(1, recovery.retryPending(10));
        assertEquals(0, recovery.retryPending(10));
        assertEquals(1, commands.size());
    }

    @Test
    void missingOrChangedSkuProofCreatesManualReviewWithoutAnyStockCommand() {
        settled(71, 51, 1);
        fixture.jdbc.update("UPDATE order_detail SET sku_id=109 WHERE id=51");
        assertEquals(1, returns.reconcilePending(10));
        assertEquals(0, returns.reconcilePending(10));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM order_return_case_inventory WHERE receipt_id=71 AND state='NEEDS_REVIEW'"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
        assertEquals(0, recovery.retryPending(10));
        assertEquals(0, commands.size());
        assertEquals(75, fixture.count("SELECT refunded_amount FROM order_store_package WHERE id=13"));
    }

    @Test
    void cumulativePhysicalReceiptsDoNotReturnMoreThanTheOriginalSkuDeduction() {
        settled(71, 51, 1);
        settled(72, 51, 2);
        assertEquals(2, returns.reconcilePending(10));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM order_return_case_inventory WHERE receipt_id=72 AND state='NEEDS_REVIEW'"));
        assertEquals(1, fixture.count("SELECT SUM(quantity) FROM inventory_return_receipt_line"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
    }

    @Test
    void rolledBackReceiptAndRefundPendingBatchNeverEnterStockProcessing() {
        settled(71, 51, 1);
        receiptProof = CommitState.ROLLED_BACK;
        assertEquals(0, returns.reconcilePending(10));
        fixture.jdbc.update("UPDATE order_return_case_receipt SET state='PENDING',settled_at=NULL WHERE id=71");
        receiptProof = CommitState.COMMITTED;
        assertEquals(0, returns.reconcilePending(10));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM order_return_case_inventory"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
    }

    @Test
    void concurrentReconciliationDoesNotDuplicateTheStockReceipt() throws Exception {
        settled(71, 51, 1);
        var second = new ReturnCaseInventoryReconciler(fixture.jdbc, fixture.manager, recovery);
        var go = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var firstResult = executor.submit(() -> { go.await(); return returns.reconcilePending(10); });
            var secondResult = executor.submit(() -> { go.await(); return second.reconcilePending(10); });
            go.countDown();
            assertEquals(1, firstResult.get(7, TimeUnit.SECONDS) + secondResult.get(7, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(7, TimeUnit.SECONDS));
        }
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
    }

    private void settled(long id, long orderLine, int quantity) {
        fixture.jdbc.update("INSERT INTO order_return_case_receipt (id,order_id,package_id,case_id,merchant_id,request_key,"
                        + "case_version,payment_ledger_id,goods_minor,freight_minor,state,global_xid,settled_at) "
                        + "VALUES (?,91,13,40,7,?,3,64,75,0,'SETTLED',?,NOW(6))",
                id, "case-receipt-" + id, RECEIPT_XID);
        fixture.jdbc.update("INSERT INTO order_return_case_receipt_line VALUES (?,?,?)", id, orderLine, quantity);
    }

    private static InventoryCommandLineDTO line(long itemId, long skuId, int amount) {
        var line = new InventoryCommandLineDTO();
        line.setItemId(itemId);
        line.setSkuId(skuId);
        line.setOrderLineRef("91:" + skuId);
        line.setNum(amount);
        return line;
    }
}
