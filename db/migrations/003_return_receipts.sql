-- Trade database only. Additive/replayable; preserves all prior recovery tasks.
ALTER TABLE inventory_recovery_task MODIFY reason VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL;
CREATE TABLE IF NOT EXISTS inventory_return_authorization (
  order_id BIGINT NOT NULL,
  merchant_id BIGINT NOT NULL,
  global_xid VARCHAR(128) NULL,
  approved_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (order_id, merchant_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS inventory_return_receipt (
  receipt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  merchant_id BIGINT NOT NULL,
  receipt_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  order_id BIGINT NOT NULL,
  payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  global_xid VARCHAR(128) NULL,
  received_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_merchant_receipt (merchant_id, receipt_key),
  KEY idx_return_order (order_id)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS inventory_return_receipt_line (
  line_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  receipt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  order_detail_id BIGINT NOT NULL,
  order_line_ref VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  item_id BIGINT NOT NULL,
  sku_id BIGINT NOT NULL,
  quantity INT NOT NULL,
  UNIQUE KEY uk_receipt_line (receipt_id, order_detail_id),
  KEY idx_returned_line (order_detail_id),
  CONSTRAINT fk_return_receipt FOREIGN KEY (receipt_id) REFERENCES inventory_return_receipt (receipt_id),
  CONSTRAINT ck_return_quantity CHECK (quantity > 0)
) ENGINE=InnoDB;
