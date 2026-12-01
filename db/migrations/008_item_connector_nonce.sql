-- Additive replay protection for signed source-connector reads.
-- Apply to each isolated item/trade test schema first; never auto-run at application startup.
CREATE TABLE IF NOT EXISTS connector_request_nonce (
    key_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    nonce VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (key_id, nonce),
    KEY idx_connector_nonce_expiry (expires_at)
) ENGINE=InnoDB;
