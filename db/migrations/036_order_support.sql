CREATE TABLE IF NOT EXISTS order_package_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    package_id BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    actor_type VARCHAR(16) NOT NULL,
    action VARCHAR(32) NOT NULL,
    detail VARCHAR(500),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY idx_package_event (package_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS order_dispute (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    package_id BIGINT NOT NULL,
    buyer_id BIGINT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    description VARCHAR(500) NOT NULL,
    evidence VARCHAR(500),
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    resolution VARCHAR(500),
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    resolved_at DATETIME(6),
    UNIQUE KEY uk_dispute_package_kind (package_id, kind),
    KEY idx_dispute_status (status, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
