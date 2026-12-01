-- Additive technical records only. No stock updates or automatic historical baseline initialization.
-- Requires 20261014_01_sku_inventory.sql; deployment must pause/reconcile writers before explicit baselining.
CREATE TABLE IF NOT EXISTS item_detail_cache_state (
    item_id BIGINT NOT NULL PRIMARY KEY,
    version_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS item_detail_cache_event (
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    item_id BIGINT NOT NULL,
    before_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    after_token CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    global_xid VARCHAR(128) COLLATE utf8mb4_bin NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_cache_event_item (item_id,created_at,event_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Independent consumer state: no FK or mutation of an uncommitted AT producer event.
CREATE TABLE IF NOT EXISTS item_detail_cache_delivery (
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    commit_proven BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    last_error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    KEY idx_cache_delivery_due (status,next_attempt_at,event_id)
) ENGINE=InnoDB;

INSERT IGNORE INTO inventory_schema_version(version) VALUES ('20261017_01_item_detail_cache');
