CREATE TABLE IF NOT EXISTS order_return_freight (
    case_id BIGINT NOT NULL PRIMARY KEY,
    waybill_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    amount_minor INT NOT NULL,
    state VARCHAR(20) NOT NULL,
    confirmed_by BIGINT NULL,
    confirmed_at DATETIME(6) NULL,
    settled_at DATETIME(6) NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    CONSTRAINT fk_freight_case FOREIGN KEY (case_id) REFERENCES order_return_case(id),
    CONSTRAINT ck_freight_amount CHECK (amount_minor > 0),
    CONSTRAINT ck_freight_state CHECK (state IN ('REQUESTED','DECLINED','APPROVED','INSUFFICIENT','PAID')),
    KEY idx_freight_pending (state, updated_at, case_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
