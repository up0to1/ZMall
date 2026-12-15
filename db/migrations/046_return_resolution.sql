CREATE TABLE IF NOT EXISTS order_return_case_resolution (
    case_id BIGINT NOT NULL PRIMARY KEY,
    case_version BIGINT NOT NULL,
    actor_id BIGINT NOT NULL,
    decision VARCHAR(16) NOT NULL,
    note VARCHAR(500) NOT NULL,
    payment_ledger_id BIGINT NULL,
    resolved_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_return_resolution_case FOREIGN KEY (case_id) REFERENCES order_return_case(id),
    CONSTRAINT chk_return_resolution_decision CHECK (
        (decision='RESUME' AND payment_ledger_id IS NOT NULL AND payment_ledger_id>0)
        OR (decision='CLOSE' AND payment_ledger_id IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
