-- Additive trade-database migration. Apply only after backup and release gates.
-- Mapping lifetime must cover the original order; never expire a key to permit a retry.
CREATE TABLE IF NOT EXISTS checkout_request (
  id BIGINT NOT NULL PRIMARY KEY,
  user_id BIGINT NOT NULL,
  request_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  order_id BIGINT NULL,
  global_xid VARCHAR(128) NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_checkout_user_key (user_id,request_key),
  KEY idx_checkout_order (order_id)
) ENGINE=InnoDB;

-- A separately committed fence preserves the old XID even when the business branch is undone.
-- It records attempts only: never place orders or stock mutations in this independent transaction.
CREATE TABLE IF NOT EXISTS checkout_attempt_fence (
  id BIGINT NOT NULL PRIMARY KEY,
  user_id BIGINT NOT NULL,
  request_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  attempt_xid VARCHAR(128) NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_attempt_user_key (user_id,request_key)
) ENGINE=InnoDB;
