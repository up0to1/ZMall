CREATE TABLE IF NOT EXISTS order_return_case_inventory (
    receipt_id BIGINT NOT NULL PRIMARY KEY,
    state VARCHAR(16) NOT NULL,
    inventory_receipt_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    reason_code VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_case_inventory_receipt (inventory_receipt_id),
    KEY idx_case_inventory_review (state, receipt_id),
    CONSTRAINT fk_case_inventory_financial_receipt FOREIGN KEY (receipt_id) REFERENCES order_return_case_receipt(id),
    CONSTRAINT fk_case_inventory_stock_receipt FOREIGN KEY (inventory_receipt_id) REFERENCES inventory_return_receipt(receipt_id),
    CONSTRAINT chk_case_inventory_state CHECK ((state='QUEUED' AND inventory_receipt_id IS NOT NULL AND reason_code IS NULL)
        OR (state='NEEDS_REVIEW' AND inventory_receipt_id IS NULL AND reason_code IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
