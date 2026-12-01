-- Apply only to the trade database, after backup and release gates. No changes to legacy orders.
CREATE TABLE IF NOT EXISTS sku_order_inventory (
  order_id BIGINT NOT NULL PRIMARY KEY,
  deduct_payload JSON NOT NULL,
  global_xid VARCHAR(128) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS inventory_recovery_task (
  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  order_id BIGINT NOT NULL,
  reason VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  operation_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  payload JSON NULL,
  global_xid VARCHAR(128) NULL,
  status VARCHAR(24) NOT NULL,
  attempts INT NOT NULL DEFAULT 0,
  next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  lease_token VARCHAR(36) NULL,
  lease_until DATETIME(6) NULL,
  last_error_code VARCHAR(64) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_order_reason (order_id, reason),
  KEY idx_pending (status, next_attempt_at, id),
  KEY idx_lease (status, lease_until, id)
) ENGINE=InnoDB;
