CREATE TABLE IF NOT EXISTS merchant_agent_commands (
    command_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
    merchant_id BIGINT NOT NULL,
    source_client_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation_key VARCHAR(128) COLLATE utf8mb4_bin NOT NULL,
    actor_user_id BIGINT NOT NULL,
    action VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmation_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    confirmation_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    result_json JSON NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    completed_at DATETIME(6) NULL,
    UNIQUE KEY uk_agent_command_source (source_client_id, operation_key),
    KEY idx_agent_command_merchant (merchant_id, actor_user_id, created_at),
    CONSTRAINT ck_agent_command_state CHECK (status IN ('PENDING', 'SUCCEEDED')),
    CONSTRAINT ck_agent_command_action CHECK (action IN (
        'purchase.register', 'purchase.cancel', 'receipt.allocate', 'inventory.receive', 'inventory.adjust'
    )),
    CONSTRAINT ck_agent_command_actor CHECK (merchant_id > 0 AND actor_user_id > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO inventory_schema_version(version) VALUES ('20261108_02_agent_command_ledger');
