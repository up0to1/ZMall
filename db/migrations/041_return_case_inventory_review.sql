CREATE TABLE IF NOT EXISTS order_return_case_inventory_audit (
    receipt_id BIGINT NOT NULL,
    action VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    actor_id BIGINT NOT NULL,
    note VARCHAR(500) NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (receipt_id, action),
    CONSTRAINT fk_case_inventory_audit_receipt FOREIGN KEY (receipt_id) REFERENCES order_return_case_inventory(receipt_id),
    CONSTRAINT chk_case_inventory_audit_action CHECK (action IN ('EXPLANATION', 'NO_RESTOCK')),
    CONSTRAINT chk_case_inventory_audit_actor CHECK (actor_id > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
