package com.hmall.trade.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hmall.api.client.ItemClient;
import com.hmall.api.dto.*;
import com.hmall.trade.domain.dto.ReturnReceiptDTO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import io.seata.core.context.RootContext;
import com.hmall.common.connector.GlobalCommitVerifier.CommitState;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InventoryReturnReceiptTest {
    private TradeInventoryFixture fixture;
    private InventoryRecoveryService recovery;
    private InventoryReturnReceiptService receipts;
    @BeforeEach void setup() throws Exception {
        fixture = new TradeInventoryFixture(); fixture.migrate(); fixture.migrate("003_return_receipts.sql");
        fixture.jdbc.execute("CREATE TABLE `order` (id BIGINT PRIMARY KEY,status INT,order_type INT,consign_time DATETIME)");
        fixture.jdbc.execute("CREATE TABLE order_detail (id BIGINT PRIMARY KEY,order_id BIGINT,merchant_id BIGINT,item_id BIGINT,sku_id BIGINT,num INT)");
        fixture.jdbc.update("INSERT INTO `order` VALUES (900,5,1,NOW())");
        fixture.jdbc.update("INSERT INTO order_detail VALUES (11,900,7,1,101,3),(12,900,7,1,102,2)");
        recovery = new InventoryRecoveryService(fixture.jdbc, fixture.manager, mock(ItemClient.class));
        receipts = new InventoryReturnReceiptService(fixture.jdbc, fixture.manager, recovery);
        InventoryCommandDTO command = new InventoryCommandDTO(); command.setOperationKey("order:900"); command.setOperationType("DEDUCT");
        List<InventoryCommandLineDTO> rows = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            var row = new InventoryCommandLineDTO(); row.setItemId(1L); row.setSkuId(101L + i);
            row.setOrderLineRef("900:" + (101 + i)); row.setNum(i == 0 ? 3 : 2); rows.add(row);
        }
        command.setLines(rows); fixture.tx.executeWithoutResult(tx -> recovery.recordDeduction(900, command));
    }
    @AfterEach void cleanup() throws Exception { if (fixture != null) fixture.close(); }
    private ReturnReceiptDTO request(long rowId, int quantity) {
        var line = new ReturnReceiptDTO.Line(); line.setOrderDetailId(rowId); line.setQuantity(quantity);
        var input = new ReturnReceiptDTO(); input.setLines(List.of(line)); return input;
    }
    private void authorize() { fixture.tx.executeWithoutResult(tx -> receipts.authorize(900, 7L)); }

    @Test void refundedStoreCanRegisterReceiptWhileOtherPackageRemainsOpen() throws Exception {
        fixture.migrate("025_store_packages.sql");
        authorize();
        fixture.jdbc.update("UPDATE `order` SET status=3 WHERE id=900");
        fixture.jdbc.update("INSERT INTO order_store_package (order_id,merchant_id,status,paid_amount) "
                + "VALUES (900,7,5,1000),(900,8,3,2000)");

        assertThrows(IllegalArgumentException.class, () -> receipts.receive(900, 8L, "other-store", request(11, 1)));
        var result = receipts.receive(900, 7L, "store-seven", request(11, 1));
        assertEquals("PENDING", result.getStatus());
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt WHERE merchant_id=7"));
    }

    @Test void approvalRecordsAuthorizationWithoutCreatingStockRecovery() throws Exception {
        authorize();
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_return_authorization WHERE order_id=900 AND merchant_id=7"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
        fixture.migrate("003_return_receipts.sql");
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_return_authorization"));
    }
    @Test void previewShowsOnlyAuthorizedQuantitiesAndDistinguishesRegisteredFromRestored() {
        fixture.jdbc.execute("ALTER TABLE order_detail ADD COLUMN name VARCHAR(200)");
        assertTrue(receipts.preview(900, 7L).isEmpty());
        authorize();
        assertTrue(receipts.preview(900, 8L).isEmpty());
        var before = receipts.preview(900, 7L).get(0);
        assertEquals("11", before.getOrderDetailId());
        assertEquals(3, before.getRemaining());
        var receipt = receipts.receive(900, 7L, "preview-box", request(11, 1));
        var registered = receipts.preview(900, 7L).get(0);
        assertEquals(1, registered.getRegistered());
        assertEquals(0, registered.getRestored());
        assertEquals(2, registered.getRemaining());
        fixture.jdbc.update("UPDATE inventory_recovery_task SET status='SUCCEEDED' WHERE operation_key=?", receipt.getOperationKey());
        assertEquals(1, receipts.preview(900, 7L).get(0).getRestored());
    }
    @Test void partialReceiptReplaysSameIdAndQueuesOnlyActuallyReceivedQuantity() throws Exception {
        authorize();
        var first = receipts.receive(900, 7L, "return-box-1", request(11, 1)); assertNotNull(first);
        var retry = receipts.receive(900, 7L, "return-box-1", request(11, 1));
        assertEquals(first.getReceiptId(), retry.getReceiptId());
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
        assertEquals(1, fixture.count("SELECT SUM(quantity) FROM inventory_return_receipt_line"));
        String payload = fixture.jdbc.queryForObject("SELECT payload FROM inventory_recovery_task", String.class);
        var restore = new ObjectMapper().readValue(payload, InventoryCommandDTO.class);
        assertEquals("RESTORE", restore.getOperationType()); assertEquals("order:900", restore.getOriginalOperationKey());
        assertEquals(1, restore.getLines().size()); assertEquals(1, restore.getLines().get(0).getNum());
        assertEquals(101L, restore.getLines().get(0).getSkuId()); assertEquals("900:101", restore.getLines().get(0).getOrderLineRef());
    }
    @Test void missingApprovalWrongMerchantAndUnknownOriginalSkuCannotReceive() {
        assertThrows(IllegalArgumentException.class, () -> receipts.receive(900, 7L, "box-1", request(11, 1)));
        authorize();
        assertThrows(SecurityException.class, () -> receipts.receive(900, 8L, "box-1", request(11, 1)));
        fixture.jdbc.update("UPDATE order_detail SET sku_id=NULL WHERE id=11");
        assertThrows(IllegalArgumentException.class, () -> receipts.receive(900, 7L, "box-1", request(11, 1)));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
    }
    @Test void changedReplayAndOverReturnDoNotCreateExtraRecords() {
        authorize(); assertNotNull(receipts.receive(900, 7L, "box-1", request(11, 2)));
        assertThrows(IllegalStateException.class, () -> receipts.receive(900, 7L, "box-1", request(11, 1)));
        assertThrows(IllegalArgumentException.class, () -> receipts.receive(900, 7L, "box-2", request(11, 2)));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
        assertEquals(1, fixture.count("SELECT COUNT(*) FROM inventory_recovery_task"));
    }
    @Test void twoConcurrentReceiptsCannotBothClaimLastReturnableUnit() throws Exception {
        authorize(); receipts.receive(900, 7L, "box-0", request(11, 2));
        var gate = new CountDownLatch(1); var executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (int i=1; i<=2; i++) { final String key = "box-" + i;
                futures.add(executor.submit(() -> { gate.await();
                    try { return receipts.receive(900, 7L, key, request(11, 1)) != null; }
                    catch (IllegalArgumentException expected) { return false; }
                }));
            }
            gate.countDown(); int accepted=0;
            for (Future<Boolean> future : futures) if (future.get(10, TimeUnit.SECONDS)) accepted++;
            assertEquals(1, accepted); assertEquals(3, fixture.count("SELECT SUM(quantity) FROM inventory_return_receipt_line"));
        } finally { gate.countDown(); executor.shutdownNow(); executor.awaitTermination(10, TimeUnit.SECONDS); }
    }
    @Test void queueWriteFailureRollsBackReceiptAndReceivedQuantity() {
        authorize(); fixture.jdbc.execute("DROP TABLE inventory_recovery_task");
        assertThrows(RuntimeException.class, () -> receipts.receive(900, 7L, "box-1", request(11, 1)));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt"));
        assertEquals(0, fixture.count("SELECT COUNT(*) FROM inventory_return_receipt_line"));
    }
    @Test void globallyApprovedReturnRequiresPositiveAuthorizationCommitProof() {
        var state=new AtomicReference<>(CommitState.PENDING);
        recovery=new InventoryRecoveryService(fixture.jdbc,fixture.manager,mock(ItemClient.class),xid->state.get());
        receipts=new InventoryReturnReceiptService(fixture.jdbc,fixture.manager,recovery);
        RootContext.bind("test-return-approval-xid");
        try { authorize(); } finally { RootContext.unbind(); }
        assertThrows(IllegalStateException.class,()->receipts.receive(900,7L,"box-1",request(11,1)));
        state.set(CommitState.COMMITTED);
        assertNotNull(receipts.receive(900,7L,"box-1",request(11,1)));
        assertEquals(1,fixture.count("SELECT COUNT(*) FROM inventory_global_decision WHERE xid='test-return-approval-xid' AND terminal_state='COMMITTED'"));
    }
}
