-- Order-line quantities released under the pre-SKU inventory model.
-- These units are held by SPU until a physical SKU can be verified.
CREATE TABLE IF NOT EXISTS legacy_stock_release (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT NOT NULL,
    order_detail_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    merchant_id BIGINT NULL,
    quantity INT NOT NULL,
    package_id BIGINT NULL,
    released_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_legacy_release_detail (order_detail_id),
    KEY idx_legacy_release_item (item_id, released_at),
    CONSTRAINT ck_legacy_release_quantity CHECK (quantity > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
