-- Additive, replayable migration. Run against the selected item-service schema.
-- Does not alter existing quantities or guess historical SKU associations.
CREATE TABLE IF NOT EXISTS inventory_schema_version (
    version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    applied_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

SET @has_sku_revision = (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'sku' AND column_name = 'revision'
);
SET @add_sku_revision = IF(@has_sku_revision = 0,
    'ALTER TABLE sku ADD COLUMN revision BIGINT NOT NULL DEFAULT 0', 'SELECT 1');
PREPARE inventory_migration_statement FROM @add_sku_revision;
EXECUTE inventory_migration_statement;
DEALLOCATE PREPARE inventory_migration_statement;

CREATE TABLE IF NOT EXISTS inventory_operation (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    operation_key VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    operation_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    global_xid VARCHAR(128) COLLATE utf8mb4_bin NULL,
    result_json JSON NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_inventory_operation (operation_key, operation_type),
    KEY idx_inventory_global_xid (global_xid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS inventory_movement (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    operation_id BIGINT NOT NULL,
    order_line_ref VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    item_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    delta INT NOT NULL,
    before_qty INT NOT NULL,
    after_qty INT NOT NULL,
    revision BIGINT NOT NULL,
    original_movement_id BIGINT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_inventory_operation_line (operation_id, order_line_ref),
    KEY idx_inventory_sku_revision (sku_id, revision),
    KEY idx_inventory_original (original_movement_id),
    CONSTRAINT fk_movement_operation FOREIGN KEY (operation_id) REFERENCES inventory_operation(id),
    CONSTRAINT fk_movement_original FOREIGN KEY (original_movement_id) REFERENCES inventory_movement(id),
    CONSTRAINT ck_movement_quantities CHECK (before_qty >= 0 AND after_qty >= 0),
    CONSTRAINT ck_movement_delta CHECK (after_qty - before_qty = delta)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS inventory_receipt (
    receipt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    receipt_key VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    operation_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_receipt_request (merchant_id, receipt_key),
    UNIQUE KEY uk_receipt_operation (operation_id),
    CONSTRAINT fk_receipt_operation FOREIGN KEY (operation_id) REFERENCES inventory_operation(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS inventory_receipt_line (
    line_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    receipt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    item_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    inventory_revision BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_receipt_line_sku (sku_id, inventory_revision),
    CONSTRAINT fk_receipt_line_receipt FOREIGN KEY (receipt_id) REFERENCES inventory_receipt(receipt_id),
    CONSTRAINT ck_receipt_positive_quantity CHECK (quantity > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS connector_outbox (
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    event_type VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    merchant_id BIGINT NOT NULL,
    resource_id VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    resource_revision BIGINT NOT NULL,
    global_xid VARCHAR(128) COLLATE utf8mb4_bin NULL,
    payload JSON NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NULL,
    last_error_code VARCHAR(64) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    delivered_at DATETIME(6) NULL,
    KEY idx_connector_outbox_pending (status, next_attempt_at, created_at),
    KEY idx_connector_outbox_xid (global_xid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO inventory_schema_version(version) VALUES ('20261014_01_sku_inventory');
