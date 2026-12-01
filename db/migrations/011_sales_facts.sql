-- Additive trade-service facts. Apply only to an isolated trade schema during this implementation phase.
-- Existing orders are deliberately not backfilled: unverifiable SKU/payment history remains incomplete.
CREATE TABLE IF NOT EXISTS sales_line_fact (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    order_detail_id BIGINT NOT NULL,
    source_fact_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    merchant_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    paid_quantity INT NOT NULL,
    paid_at DATETIME(6) NOT NULL,
    global_xid VARCHAR(128) COLLATE utf8mb4_bin NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_sales_order_line (order_detail_id),
    UNIQUE KEY uk_sales_source_fact (source_fact_ref),
    KEY idx_sales_merchant_day (merchant_id, paid_at, id),
    KEY idx_sales_sku_day (merchant_id, sku_id, paid_at),
    CONSTRAINT ck_sales_paid_quantity CHECK (paid_quantity > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sales_reversal_fact (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    source_fact_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_detail_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    source_type VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    source_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    occurred_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    global_xid VARCHAR(128) COLLATE utf8mb4_bin NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_sales_reversal_source (source_fact_ref),
    KEY idx_sales_reversal_line (order_detail_id),
    KEY idx_sales_reversal_sku (merchant_id, sku_id, occurred_at),
    CONSTRAINT ck_sales_reversal_quantity CHECK (quantity > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS sales_daily_aggregate (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    sku_id BIGINT NOT NULL,
    sales_day DATE NOT NULL,
    paid_quantity BIGINT NOT NULL DEFAULT 0,
    reversed_quantity BIGINT NOT NULL DEFAULT 0,
    revision BIGINT NOT NULL DEFAULT 1,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_sales_daily_sku (merchant_id, sku_id, sales_day),
    KEY idx_sales_daily_page (merchant_id, sales_day, id),
    CONSTRAINT ck_sales_daily_quantities CHECK (paid_quantity >= 0 AND reversed_quantity >= 0 AND reversed_quantity <= paid_quantity)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
