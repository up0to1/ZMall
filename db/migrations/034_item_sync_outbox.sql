-- Outfit projection invalidations. Append inside the product/inventory transaction;
-- independent delivery records must never modify a Seata producer's undo image.
CREATE TABLE IF NOT EXISTS item_sync_event (
    event_seq BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
    item_id BIGINT NOT NULL,
    global_xid VARCHAR(128) COLLATE utf8mb4_bin NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_item_sync_item (item_id,event_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS item_sync_delivery (
    event_seq BIGINT NOT NULL PRIMARY KEY,
    commit_proven BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    last_error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    KEY idx_item_sync_due (status,next_attempt_at,event_seq)
) ENGINE=InnoDB;

INSERT IGNORE INTO inventory_schema_version(version) VALUES ('034_item_sync_outbox');
