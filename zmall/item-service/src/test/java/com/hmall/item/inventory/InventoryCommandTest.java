package com.hmall.item.inventory;

import com.hmall.api.dto.InventoryCommandDTO;
import com.hmall.api.dto.InventoryCommandLineDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class InventoryCommandTest {
    private MysqlFixture fixture;
    private InventoryCommandService service;

    @BeforeEach void setup() throws Exception {
        fixture = MysqlFixture.open();
        fixture.seedLegacy();
        fixture.migrate();
        fixture.prepareCacheBaseline();
        var source = new SingleConnectionDataSource(fixture.db, true);
        service = new InventoryCommandService(new JdbcTemplate(source), new DataSourceTransactionManager(source));
    }

    @AfterEach void cleanup() throws Exception {
        if (fixture != null) fixture.close();
    }

    private InventoryCommandDTO command(String key, String type, int quantity) {
        var line = new InventoryCommandLineDTO();
        line.setOrderLineRef("900:101"); line.setItemId(1L); line.setSkuId(101L); line.setNum(quantity);
        var command = new InventoryCommandDTO();
        command.setOperationKey(key); command.setOperationType(type); command.setLines(Collections.singletonList(line));
        return command;
    }

    private long stock() throws Exception { return fixture.scalar("SELECT stock FROM sku WHERE id = 101"); }

    @Test void deductionRekeysDetailOnceAndFailedCommandKeepsVersion() throws Exception {
        var db=new JdbcTemplate(fixture.newDataSource());
        String before=db.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);
        var deduct=command("order:cache","DEDUCT",2);service.execute(deduct);
        String after=db.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class);
        assertNotEquals(before,after);service.execute(deduct);
        assertEquals(after,db.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class));
        assertEquals(1,fixture.scalar("SELECT COUNT(*) FROM item_detail_cache_event"));
        assertThrows(IllegalArgumentException.class,()->service.execute(command("order:failed","DEDUCT",99)));
        assertEquals(after,db.queryForObject("SELECT version_token FROM item_detail_cache_state WHERE item_id=1",String.class));
    }

    @Test void disableAndEnablePreserveQuantityAndReplayWithoutDoubleRevision() throws Exception {
        fixture.applyMigration("006_catalog_revision.sql");
        var disable = command("status:7:one", "SET_STATUS", 0); disable.setMerchantId(7L);
        disable.setExpectedRevisions(Collections.singletonMap("101",0L));
        var result = assertDoesNotThrow(() -> service.execute(disable));
        assertEquals(result.getOperationId(), service.execute(disable).getOperationId());
        assertEquals(5, stock());
        assertEquals(0, fixture.scalar("SELECT status FROM sku WHERE id=101"));
        assertEquals(4, fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(1, fixture.scalar("SELECT revision FROM sku WHERE id=101"));
        assertEquals(1, fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
        var enable = command("status:7:two", "SET_STATUS", 1); enable.setMerchantId(7L);
        enable.setExpectedRevisions(Collections.singletonMap("101",1L)); service.execute(enable);
        assertEquals(9, fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(2, fixture.scalar("SELECT revision FROM sku WHERE id=101"));
        assertEquals(0, fixture.scalar("SELECT SUM(ABS(delta)) FROM inventory_movement"));
        assertEquals(4, fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
    }

    private InventoryCommandDTO skuStatus(String key,int target,long revision) throws Exception {
        var command=command(key,"SET_STATUS",target); command.setMerchantId(7L);
        command.setExpectedRevisions(Collections.singletonMap("101",revision)); return command;
    }

    private void statusSchema() throws Exception {
        fixture.execute("ALTER TABLE item MODIFY status INT NULL");
        fixture.applyMigration("006_catalog_revision.sql");
    }

    @Test void deductionRejectsSeckillItemsBeforeCreatingAnOperation() throws Exception {
        fixture.execute("UPDATE item SET item_type=2 WHERE id=1");

        assertThrows(IllegalArgumentException.class, () -> service.execute(command("order:seckill", "DEDUCT", 1)));

        assertEquals(5, stock());
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
    }

    @Test void statusChangeChecksMerchantVersionAndStablePayload() throws Exception {
        statusSchema(); var disable=skuStatus("status:one",0,0); disable.setMerchantId(8L);
        assertThrows(InventoryAuthorizationException.class,()->service.execute(disable));
        disable.setMerchantId(7L); disable.setExpectedRevisions(null);
        assertThrows(IllegalArgumentException.class,()->service.execute(disable));
        disable.setExpectedRevisions(Collections.singletonMap("101",99L));
        assertThrows(InventoryConflictException.class,()->service.execute(disable));
        disable.setExpectedRevisions(Collections.singletonMap("101",0L)); service.execute(disable);
        assertThrows(InventoryConflictException.class,()->service.execute(skuStatus("status:one",1,1)));
        assertEquals(1,fixture.scalar("SELECT revision FROM sku WHERE id=101"));
    }

    @Test void disabledSkuRestoresOriginalOrderAndPublishesZeroSaleableStock() throws Exception {
        statusSchema(); service.execute(command("order:900","DEDUCT",2));
        service.execute(skuStatus("status:one",0,1));
        var restore=command("cancel:900","RESTORE",2);restore.setOriginalOperationKey("order:900");service.execute(restore);
        assertEquals(5,stock());assertEquals(4,fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(0,fixture.scalar("SELECT JSON_EXTRACT(payload,'$.available_qty') FROM connector_outbox "
                + "WHERE event_type='inventory.level.changed' AND resource_revision=3"));
        assertEquals(5,fixture.scalar("SELECT JSON_EXTRACT(payload,'$.stock_qty') FROM connector_outbox "
                + "WHERE event_type='inventory.level.changed' AND resource_revision=3"));
        assertThrows(IllegalArgumentException.class,()->service.execute(command("order:901","DEDUCT",1)));
    }

    @Test void statusAndSummaryRollbackWhenCatalogEventFails() throws Exception {
        statusSchema();fixture.execute("ALTER TABLE connector_outbox ADD CONSTRAINT ck_no_catalog "
                + "CHECK(event_type <> 'catalog.product.changed')");
        assertThrows(org.springframework.dao.DataAccessException.class,()->service.execute(skuStatus("status:one",0,0)));
        assertEquals(1,fixture.scalar("SELECT status FROM sku WHERE id=101"));
        assertEquals(5,stock());assertEquals(8,fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(0,fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
    }

    @Test void unknownOrDeletedOrSeckillParentCannotChangeSkuStatus() throws Exception {
        statusSchema();
        for(String sql:new String[]{"UPDATE item SET status=3 WHERE id=1","UPDATE item SET status=NULL WHERE id=1",
                "UPDATE item SET status=1,item_type=2 WHERE id=1","UPDATE item SET status=1,item_type=NULL WHERE id=1"}) {
            fixture.execute(sql);assertThrows(IllegalArgumentException.class,()->service.execute(skuStatus("status:one",0,0)));
        }
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
    }

    @Test void statusBatchCannotApplyTwoConflictingChangesToSameSku() throws Exception {
        statusSchema();var change=skuStatus("status:duplicate",0,0);
        var second=new InventoryCommandLineDTO();second.setSkuId(101L);second.setItemId(1L);
        second.setOrderLineRef("different");second.setNum(1);
        change.setLines(Arrays.asList(change.getLines().get(0),second));
        assertThrows(IllegalArgumentException.class,()->service.execute(change));
        assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
        assertEquals(0,fixture.scalar("SELECT revision FROM sku WHERE id=101"));
    }

    @Test void disableAndDeductSerializeOnParentAndCannotUseStaleRevision() throws Exception {
        statusSchema();var source=fixture.newDataSource();
        var concurrent=new InventoryCommandService(new JdbcTemplate(source),new DataSourceTransactionManager(source));
        var disable=skuStatus("status:concurrent",0,0);var pool=Executors.newFixedThreadPool(2);
        var start=new CountDownLatch(1);
        try {
            var first=pool.submit(()->{start.await();try{concurrent.execute(disable);return 1;}catch(IllegalArgumentException expected){return 0;}});
            var second=pool.submit(()->{start.await();try{concurrent.execute(command("order:concurrent","DEDUCT",2));return 1;}
                catch(IllegalArgumentException expected){return 0;}});
            start.countDown();assertEquals(1,first.get(30,TimeUnit.SECONDS)+second.get(30,TimeUnit.SECONDS));
            assertEquals(1,fixture.scalar("SELECT revision FROM sku WHERE id=101"));
            if(fixture.scalar("SELECT status FROM sku WHERE id=101")==0) {
                assertEquals(5,stock());assertEquals(4,fixture.scalar("SELECT stock FROM item WHERE id=1"));
            } else {assertEquals(3,stock());assertEquals(7,fixture.scalar("SELECT stock FROM item WHERE id=1"));}
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(30,TimeUnit.SECONDS));}
    }

    @Test void legacySingleSkuAdjustmentUsesLedgerAndReplaysAfterCatalogExpands() throws Exception {
        statusSchema();fixture.execute("DELETE FROM sku WHERE id=102");
        var adjust=command("legacy-adjust:7:one","LEGACY_ADJUST",10);adjust.setMerchantId(7L);
        adjust.setExpectedRevisions(Collections.singletonMap("101",0L));
        var first=assertDoesNotThrow(()->service.execute(adjust));
        assertEquals(10,stock());assertEquals(10,fixture.scalar("SELECT stock FROM item WHERE id=1"));
        assertEquals(5,fixture.scalar("SELECT delta FROM inventory_movement"));
        fixture.execute("INSERT INTO sku(id,spu_id,stock,status,is_default,revision) VALUES(102,1,4,1,0,0)");
        assertEquals(first.getOperationId(),service.execute(adjust).getOperationId());
        assertEquals(10,stock());assertEquals(1,fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
    }

    @Test void legacyMultiSkuAdjustmentCannotGuessEvenIfOnlyOneSkuIsEnabled() throws Exception {
        statusSchema();fixture.execute("UPDATE sku SET status=0 WHERE id=102");
        var adjust=command("legacy-adjust:7:one","LEGACY_ADJUST",10);adjust.setMerchantId(7L);
        adjust.setExpectedRevisions(Collections.singletonMap("101",0L));
        IllegalArgumentException error=assertThrows(IllegalArgumentException.class,()->service.execute(adjust));
        assertTrue(error.getMessage().contains("SKU_REQUIRED"));
        assertEquals(5,stock());assertEquals(0,fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
    }

    @Test void realSchemaTinyintBooleanFlagsRemainDeductible() throws Exception {
        fixture.execute("ALTER TABLE sku MODIFY status TINYINT(1) NOT NULL DEFAULT 1,MODIFY is_default TINYINT(1) NOT NULL DEFAULT 0");
        assertDoesNotThrow(()->service.execute(command("order:flags","DEDUCT",1)));
        assertEquals(4,stock());
    }

    @Test void replayReturnsOriginalOperationWithoutDeductingAgain() throws Exception {
        var first = service.execute(command("order:900", "DEDUCT", 2));
        var second = service.execute(command("order:900", "DEDUCT", 2));
        assertEquals(first.getOperationId(), second.getOperationId());
        assertEquals(3, stock());
        assertEquals(7, fixture.scalar("SELECT stock FROM item WHERE id = 1"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM connector_outbox"));
    }

    @Test void sameKeyWithDifferentQuantityIsRejected() throws Exception {
        service.execute(command("order:900", "DEDUCT", 2));
        assertThrows(InventoryConflictException.class, () -> service.execute(command("order:900", "DEDUCT", 3)));
        assertEquals(3, stock());
    }

    @Test void insufficientSecondLineRollsBackFirstLineAndLedger() throws Exception {
        var command = command("order:901", "DEDUCT", 2);
        var second = new InventoryCommandLineDTO();
        second.setOrderLineRef("901:102"); second.setItemId(1L); second.setSkuId(102L); second.setNum(99);
        command.setLines(Arrays.asList(command.getLines().get(0), second));
        assertThrows(IllegalArgumentException.class, () -> service.execute(command));
        assertEquals(5, stock());
        assertEquals(0, fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
    }

    @Test void restoreReferencesOriginalDeductionAndCanReplayOnlyOnce() throws Exception {
        service.execute(command("order:900", "DEDUCT", 2));
        var restore = command("cancel:900", "RESTORE", 2);
        restore.setOriginalOperationKey("order:900");
        service.execute(restore); service.execute(restore);
        assertEquals(5, stock());
        var excessive = command("cancel-again:900", "RESTORE", 1);
        excessive.setOriginalOperationKey("order:900");
        assertThrows(IllegalArgumentException.class, () -> service.execute(excessive));
        assertEquals(5, stock());
    }

    @Test void orphanRestoreCannotCreateStock() throws Exception {
        var restore = command("cancel:missing", "RESTORE", 1);
        restore.setOriginalOperationKey("order:missing");
        assertThrows(IllegalArgumentException.class, () -> service.execute(restore));
        assertEquals(5, stock());
    }

    @Test void disabledSkuMayRestoreAnExistingOrderButCannotBeSold() throws Exception {
        service.execute(command("order:900", "DEDUCT", 2));
        fixture.execute("UPDATE sku SET status = 0 WHERE id = 101");
        assertThrows(IllegalArgumentException.class, () -> service.execute(command("order:901", "DEDUCT", 1)));
        var restore = command("cancel:900", "RESTORE", 2);
        restore.setOriginalOperationKey("order:900");
        service.execute(restore);
        assertEquals(5, stock());
        assertEquals(4, fixture.scalar("SELECT stock FROM item WHERE id = 1"));
    }

    @Test void receiveIsMerchantScopedAndCreatesOneStableReceipt() throws Exception {
        var receipt = command("receive:7:box1", "RECEIVE", 3);
        receipt.setMerchantId(7L);
        var first = service.execute(receipt);
        var replay = service.execute(receipt);
        assertEquals(first.getReceiptRef(), replay.getReceiptRef());
        assertNotNull(first.getReceiptRef());
        assertEquals(8, stock());
        assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_receipt_line"));
        var otherMerchant = command("receive:8:box1", "RECEIVE", 3);
        otherMerchant.setMerchantId(8L);
        assertThrows(IllegalArgumentException.class, () -> service.execute(otherMerchant));
        assertEquals(8, stock());
    }

    @Test void wrongProductAndNonpositiveQuantityAreRejected() throws Exception {
        var wrongProduct = command("wrong-product", "DEDUCT", 1);
        wrongProduct.getLines().get(0).setItemId(2L);
        assertThrows(IllegalArgumentException.class, () -> service.execute(wrongProduct));
        assertThrows(IllegalArgumentException.class, () -> service.execute(command("zero", "DEDUCT", 0)));
        assertEquals(5, stock());
    }

    @Test void staleExpectedRevisionCannotWrite() throws Exception {
        var command = command("stale", "DEDUCT", 1);
        command.setExpectedRevisions(Collections.singletonMap("101", 7L));
        assertThrows(InventoryConflictException.class, () -> service.execute(command));
        assertEquals(5, stock());
    }

    @Test void twoConnectionsCannotSellTheLastUnitTwice() throws Exception {
        fixture.execute("UPDATE sku SET stock = 1 WHERE id = 101");
        var source = fixture.newDataSource();
        var concurrent = new InventoryCommandService(new JdbcTemplate(source), new DataSourceTransactionManager(source));
        var pool = Executors.newFixedThreadPool(2);
        var start = new CountDownLatch(1);
        try {
            var first = pool.submit(() -> {
                start.await();
                try { concurrent.execute(command("concurrent:1", "DEDUCT", 1)); return 1; }
                catch (IllegalArgumentException expected) { return 0; }
            });
            var second = pool.submit(() -> {
                start.await();
                try { concurrent.execute(command("concurrent:2", "DEDUCT", 1)); return 1; }
                catch (IllegalArgumentException expected) { return 0; }
            });
            start.countDown();
            assertEquals(1, first.get(30, TimeUnit.SECONDS) + second.get(30, TimeUnit.SECONDS));
            assertEquals(0, stock());
            assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_movement"));
        } finally { pool.shutdownNow(); }
    }
}
