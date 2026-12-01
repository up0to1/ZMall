-- ZMall owns replenishment policies, purchase orders, and receipt allocation.
-- This migration adds business ledgers only; existing inventory quantities and sales facts remain unchanged.
CREATE TABLE IF NOT EXISTS merchant_replenishment_policy_versions (
    policy_version_id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    sku_scope_id BIGINT NOT NULL DEFAULT 0,
    revision BIGINT NOT NULL,
    safety_stock_qty INT NULL,
    lead_time_days INT NULL,
    target_coverage_days INT NULL,
    confirmed_by_user_id BIGINT NOT NULL,
    request_origin VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_client_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    operation_key VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_replenishment_policy_revision (merchant_id, sku_scope_id, revision),
    UNIQUE KEY uk_replenishment_policy_operation (merchant_id, operation_key),
    KEY idx_replenishment_policy_latest (merchant_id, sku_scope_id, revision DESC),
    CONSTRAINT ck_replenishment_policy_scope CHECK (sku_scope_id >= 0),
    CONSTRAINT ck_replenishment_policy_revision CHECK (revision > 0),
    CONSTRAINT ck_replenishment_policy_safety CHECK (safety_stock_qty IS NULL OR safety_stock_qty >= 0),
    CONSTRAINT ck_replenishment_policy_lead CHECK (lead_time_days IS NULL OR lead_time_days >= 0),
    CONSTRAINT ck_replenishment_policy_coverage CHECK (target_coverage_days IS NULL OR target_coverage_days > 0),
    CONSTRAINT ck_replenishment_policy_fields CHECK (
        safety_stock_qty IS NOT NULL OR lead_time_days IS NOT NULL OR target_coverage_days IS NOT NULL
    ),
    CONSTRAINT ck_replenishment_policy_origin CHECK (request_origin IN ('MERCHANT_UI', 'MALLWORK_AGENT'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS merchant_replenishment_operations (
    operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    operation_key VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    operation_type VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    result_json JSON NULL,
    actor_user_id BIGINT NOT NULL,
    request_origin VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_client_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    confirmation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    confirmation_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_replenishment_operation (merchant_id, operation_type, operation_key),
    KEY idx_replenishment_operation_actor (merchant_id, actor_user_id, created_at),
    CONSTRAINT ck_replenishment_operation_type CHECK (
        operation_type IN ('POLICY_SET', 'PURCHASE_REGISTER', 'PURCHASE_CANCEL', 'RECEIPT_ALLOCATE')
    ),
    CONSTRAINT ck_replenishment_operation_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'REJECTED')),
    CONSTRAINT ck_replenishment_operation_origin CHECK (request_origin IN ('MERCHANT_UI', 'MALLWORK_AGENT')),
    CONSTRAINT ck_replenishment_agent_confirmation CHECK (
        request_origin <> 'MALLWORK_AGENT'
        OR (source_client_id IS NOT NULL AND confirmation_id IS NOT NULL AND confirmation_hash IS NOT NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS merchant_purchase_orders (
    purchase_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    status VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    source_operation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    created_by_user_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_merchant_purchase_operation (merchant_id, source_operation_id),
    KEY idx_merchant_purchase_status (merchant_id, status, updated_at),
    CONSTRAINT fk_purchase_source_operation FOREIGN KEY (source_operation_id)
        REFERENCES merchant_replenishment_operations(operation_id),
    CONSTRAINT ck_merchant_purchase_status CHECK (
        status IN ('REGISTERED', 'IN_TRANSIT', 'PARTIALLY_RECEIVED', 'RECEIVED', 'CANCELLED')
    ),
    CONSTRAINT ck_merchant_purchase_revision CHECK (revision > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS merchant_purchase_order_lines (
    purchase_line_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    purchase_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    merchant_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    ordered_qty INT NOT NULL,
    received_qty INT NOT NULL DEFAULT 0,
    cancelled_qty INT NOT NULL DEFAULT 0,
    eta_at DATETIME(6) NOT NULL,
    revision BIGINT NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_purchase_line_sku (purchase_id, sku_id),
    KEY idx_purchase_line_pipeline (merchant_id, sku_id, eta_at, purchase_id),
    CONSTRAINT fk_purchase_line_order FOREIGN KEY (purchase_id)
        REFERENCES merchant_purchase_orders(purchase_id),
    CONSTRAINT ck_purchase_line_quantities CHECK (
        ordered_qty > 0 AND received_qty >= 0 AND cancelled_qty >= 0
        AND received_qty + cancelled_qty <= ordered_qty
    ),
    CONSTRAINT ck_purchase_line_revision CHECK (revision > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS merchant_purchase_receipt_allocations (
    allocation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    purchase_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    purchase_line_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    receipt_line_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    inventory_operation_key VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    merchant_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    actor_user_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_purchase_receipt_line (purchase_line_id, receipt_line_id),
    UNIQUE KEY uk_purchase_receipt_operation (inventory_operation_key, purchase_line_id),
    KEY idx_purchase_receipt_history (merchant_id, purchase_id, created_at),
    CONSTRAINT fk_purchase_receipt_order FOREIGN KEY (purchase_id)
        REFERENCES merchant_purchase_orders(purchase_id),
    CONSTRAINT fk_purchase_receipt_line FOREIGN KEY (purchase_line_id)
        REFERENCES merchant_purchase_order_lines(purchase_line_id),
    CONSTRAINT fk_purchase_receipt_inventory_line FOREIGN KEY (receipt_line_id)
        REFERENCES inventory_receipt_line(line_id),
    CONSTRAINT ck_purchase_receipt_quantity CHECK (quantity > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO inventory_schema_version(version) VALUES ('20261108_01_agent_replenishment_management');
