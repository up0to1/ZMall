CREATE TABLE IF NOT EXISTS order_return_case (
    id BIGINT NOT NULL PRIMARY KEY,
    order_id BIGINT NOT NULL,
    package_id BIGINT NOT NULL,
    buyer_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    request_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    reason VARCHAR(500) NOT NULL,
    status VARCHAR(24) NOT NULL,
    version BIGINT NOT NULL DEFAULT 1,
    carrier VARCHAR(100) NULL,
    tracking_number VARCHAR(80) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_return_case_request (package_id, buyer_id, request_key),
    KEY idx_return_case_package (package_id, status, id),
    CONSTRAINT chk_return_case_version CHECK (version > 0),
    CONSTRAINT chk_return_case_status CHECK (status IN ('PENDING_APPROVAL', 'AWAITING_WAYBILL',
        'AWAITING_RECEIPT', 'PARTIALLY_RECEIVED', 'COMPLETED', 'CANCELLED', 'REJECTED', 'NEEDS_REVIEW')),
    CONSTRAINT chk_return_case_waybill CHECK ((carrier IS NULL AND tracking_number IS NULL)
        OR (carrier IS NOT NULL AND tracking_number IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS order_return_case_line (
    case_id BIGINT NOT NULL,
    order_detail_id BIGINT NOT NULL,
    requested_quantity INT NOT NULL,
    received_quantity INT NOT NULL DEFAULT 0,
    PRIMARY KEY (case_id, order_detail_id),
    CONSTRAINT fk_return_case_line FOREIGN KEY (case_id) REFERENCES order_return_case(id),
    CONSTRAINT chk_return_case_quantity CHECK (requested_quantity > 0 AND received_quantity >= 0
        AND received_quantity <= requested_quantity)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
