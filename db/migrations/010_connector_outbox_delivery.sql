-- Independent relay state; never update an outbox producer row from a consumer transaction.
-- Apply to the isolated item-service schema first. This migration does not publish or delete events.
CREATE TABLE IF NOT EXISTS connector_outbox_delivery (
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    commit_proven BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING',
    attempts INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    lease_until DATETIME(6) NULL,
    last_error_code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL,
    delivered_at DATETIME(6) NULL,
    KEY idx_connector_delivery_due (status, next_attempt_at, lease_until, event_id)
) ENGINE=InnoDB;
