package com.hmall.item.inventory;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.*;

class InventoryMigrationTest {
    @Test void catalogRevisionMigrationReplaysWithoutChangingInventoryOrHistory() throws Exception {
        try (MysqlFixture fixture = MysqlFixture.open()) {
            fixture.seedLegacy(); fixture.migrate();
            assertDoesNotThrow(() -> fixture.applyMigration("006_catalog_revision.sql"));
            fixture.execute("UPDATE item SET catalog_revision=7 WHERE id=1");
            fixture.applyMigration("006_catalog_revision.sql");
            assertEquals(7, fixture.scalar("SELECT catalog_revision FROM item WHERE id=1"));
            assertEquals(8, fixture.scalar("SELECT stock FROM item WHERE id=1"));
            assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
            assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM legacy_order WHERE sku_id IS NULL"));
        }
    }
    @Test
    void migrationPreservesLegacyProductsStocksAndUnknownOrderVariants() throws Exception {
        try (MysqlFixture fixture = MysqlFixture.open()) {
            fixture.seedLegacy();
            assertDoesNotThrow(fixture::migrate, "The additive migration must be executable");
            assertEquals(2, fixture.scalar("SELECT COUNT(*) FROM sku"));
            assertEquals(8, fixture.scalar("SELECT stock FROM item WHERE id = 1"));
            assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id = 101"));
            assertEquals(0, fixture.scalar("SELECT revision FROM sku WHERE id = 101"));
            assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM legacy_order WHERE sku_id IS NULL"));
        }
    }

    @Test
    void replayDoesNotDuplicateSchemaVersionOrEraseOperations() throws Exception {
        try (MysqlFixture fixture = MysqlFixture.open()) {
            fixture.seedLegacy();
            assertDoesNotThrow(fixture::migrate);
            fixture.execute("INSERT INTO inventory_operation (operation_key, operation_type, payload_hash, status) "
                    + "VALUES ('order:900', 'DEDUCT', REPEAT('a', 64), 'SUCCEEDED')");
            assertDoesNotThrow(fixture::migrate);
            assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_operation"));
            assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_schema_version"));
            assertThrows(SQLException.class, () -> fixture.execute("INSERT INTO inventory_operation "
                    + "(operation_key, operation_type, payload_hash, status) "
                    + "VALUES ('order:900', 'DEDUCT', REPEAT('b', 64), 'SUCCEEDED')"));
        }
    }

    @Test
    void movementCannotReferToMissingOperation() throws Exception {
        try (MysqlFixture fixture = MysqlFixture.open()) {
            fixture.seedLegacy();
            assertDoesNotThrow(fixture::migrate);
            assertThrows(SQLException.class, () -> fixture.execute("INSERT INTO inventory_movement "
                    + "(operation_id, order_line_ref, item_id, sku_id, delta, before_qty, after_qty, revision) "
                    + "VALUES (999, 'line:1', 1, 101, -1, 5, 4, 1)"));
        }
    }

@Test
    void replenishmentManagementMigrationIsReplayableAndKeepsInventoryUntouched() throws Exception {
        try (MysqlFixture fixture = MysqlFixture.open()) {
            fixture.seedLegacy();
            fixture.migrate();
            assertDoesNotThrow(() -> fixture.applyMigration("019_agent_replenishment_management.sql"));
            fixture.applyMigration("019_agent_replenishment_management.sql");

            assertEquals(5, fixture.scalar("SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE table_schema=DATABASE() AND table_name IN "
                    + "('merchant_replenishment_policy_versions','merchant_replenishment_operations',"
                    + "'merchant_purchase_orders','merchant_purchase_order_lines',"
                    + "'merchant_purchase_receipt_allocations')"));
            assertEquals(8, fixture.scalar("SELECT stock FROM item WHERE id=1"));
            assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
            assertEquals(1, fixture.scalar("SELECT COUNT(*) FROM inventory_schema_version "
                    + "WHERE version='20261108_01_agent_replenishment_management'"));

            fixture.execute("INSERT INTO merchant_replenishment_policy_versions "
                    + "(merchant_id,sku_scope_id,revision,safety_stock_qty,confirmed_by_user_id,"
                    + "request_origin,operation_key) "
                    + "VALUES (7,0,1,3,7,'MERCHANT_UI','policy-default-1')");
            assertThrows(SQLException.class, () -> fixture.execute(
                    "INSERT INTO merchant_replenishment_policy_versions "
                            + "(merchant_id,sku_scope_id,revision,confirmed_by_user_id,request_origin,operation_key) "
                            + "VALUES (7,0,2,7,'MERCHANT_UI','policy-empty')"));

            assertThrows(SQLException.class, () -> fixture.execute(
                    "INSERT INTO merchant_replenishment_operations "
                            + "(operation_id,merchant_id,operation_key,operation_type,payload_hash,status,"
                            + "actor_user_id,request_origin) "
                            + "VALUES ('11111111-1111-4111-8111-111111111111',7,'bad-agent-op',"
                            + "'PURCHASE_REGISTER',REPEAT('a',64),'SUCCEEDED',7,'MALLWORK_AGENT')"));

            fixture.execute("INSERT INTO merchant_replenishment_operations "
                    + "(operation_id,merchant_id,operation_key,operation_type,payload_hash,status,"
                    + "actor_user_id,request_origin,source_client_id,confirmation_id,confirmation_hash) "
                    + "VALUES ('11111111-1111-4111-8111-111111111111',7,'purchase-op-1',"
                    + "'PURCHASE_REGISTER',REPEAT('a',64),'SUCCEEDED',7,'MALLWORK_AGENT','mallwork-agent',"
                    + "'22222222-2222-4222-8222-222222222222',REPEAT('b',64))");
            fixture.execute("INSERT INTO merchant_purchase_orders "
                    + "(purchase_id,merchant_id,status,revision,source_operation_id,created_by_user_id) "
                    + "VALUES ('33333333-3333-4333-8333-333333333333',7,'REGISTERED',1,"
                    + "'11111111-1111-4111-8111-111111111111',7)");
            fixture.execute("INSERT INTO merchant_purchase_order_lines "
                    + "(purchase_line_id,purchase_id,merchant_id,item_id,sku_id,ordered_qty,eta_at) "
                    + "VALUES ('44444444-4444-4444-8444-444444444444',"
                    + "'33333333-3333-4333-8333-333333333333',7,1,101,10,'2026-11-10 12:00:00')");

            fixture.execute("INSERT INTO inventory_operation "
                    + "(operation_key,operation_type,payload_hash,status) "
                    + "VALUES ('agent-receipt-1','RECEIVE',REPEAT('c',64),'SUCCEEDED')");
            long operationId = fixture.scalar("SELECT id FROM inventory_operation "
                    + "WHERE operation_key='agent-receipt-1'");
            fixture.execute("INSERT INTO inventory_receipt "
                    + "(receipt_id,merchant_id,receipt_key,operation_id) "
                    + "VALUES ('55555555-5555-4555-8555-555555555555',7,'agent-receipt-1'," + operationId + ")");
            fixture.execute("INSERT INTO inventory_receipt_line "
                    + "(line_id,receipt_id,item_id,sku_id,quantity,inventory_revision) "
                    + "VALUES ('66666666-6666-4666-8666-666666666666',"
                    + "'55555555-5555-4555-8555-555555555555',1,101,5,0)");
            fixture.execute("INSERT INTO merchant_purchase_receipt_allocations "
                    + "(allocation_id,purchase_id,purchase_line_id,receipt_line_id,inventory_operation_key,"
                    + "merchant_id,sku_id,quantity,actor_user_id) "
                    + "VALUES ('77777777-7777-4777-8777-777777777777',"
                    + "'33333333-3333-4333-8333-333333333333',"
                    + "'44444444-4444-4444-8444-444444444444',"
                    + "'66666666-6666-4666-8666-666666666666','agent-receipt-1',7,101,5,7)");
            assertEquals(5, fixture.scalar("SELECT quantity FROM merchant_purchase_receipt_allocations "
                    + "WHERE allocation_id='77777777-7777-4777-8777-777777777777'"));
            assertEquals(8, fixture.scalar("SELECT stock FROM item WHERE id=1"));
            assertEquals(5, fixture.scalar("SELECT stock FROM sku WHERE id=101"));
        }
    }
}
