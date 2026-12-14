CREATE TABLE IF NOT EXISTS order_return_case_receipt (
    id BIGINT NOT NULL PRIMARY KEY,
    order_id BIGINT NOT NULL,
    package_id BIGINT NOT NULL,
    case_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    request_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    case_version BIGINT NOT NULL,
    payment_ledger_id BIGINT NOT NULL,
    goods_minor BIGINT NOT NULL,
    freight_minor BIGINT NOT NULL,
    state VARCHAR(12) NOT NULL,
    global_xid VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    settled_at DATETIME(6) NULL,
    UNIQUE KEY uk_return_receipt_request (case_id, request_key),
    KEY idx_return_receipt_package (package_id, state),
    CONSTRAINT fk_return_receipt_case FOREIGN KEY (case_id) REFERENCES order_return_case(id),
    CONSTRAINT chk_return_receipt_amount CHECK (goods_minor >= 0 AND freight_minor >= 0 AND payment_ledger_id > 0),
    CONSTRAINT chk_return_receipt_state CHECK ((state='PENDING' AND settled_at IS NULL)
        OR (state='SETTLED' AND global_xid IS NOT NULL AND settled_at IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS order_return_case_receipt_line (
    receipt_id BIGINT NOT NULL,
    order_detail_id BIGINT NOT NULL,
    received_quantity INT NOT NULL,
    PRIMARY KEY (receipt_id, order_detail_id),
    CONSTRAINT fk_return_receipt_line FOREIGN KEY (receipt_id) REFERENCES order_return_case_receipt(id),
    CONSTRAINT chk_return_receipt_quantity CHECK (received_quantity > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
