CREATE TABLE IF NOT EXISTS order_return_payment_basis (
    order_id BIGINT NOT NULL PRIMARY KEY,
    checkout_coupon_id BIGINT NULL,
    checkout_goods_minor INT NOT NULL,
    checkout_discount_minor INT NOT NULL,
    charged_freight_minor INT NOT NULL,
    allocation_status VARCHAR(16) NOT NULL,
    captured_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    CONSTRAINT chk_return_basis_money CHECK (checkout_goods_minor >= 0 AND charged_freight_minor >= 0),
    CONSTRAINT chk_return_basis_status CHECK (allocation_status IN ('MATCHED', 'MANUAL_REVIEW'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS order_return_payment_line (
    order_detail_id BIGINT NOT NULL PRIMARY KEY,
    order_id BIGINT NOT NULL,
    merchant_id BIGINT NOT NULL,
    purchased_quantity INT NOT NULL,
    gross_minor BIGINT NOT NULL,
    coupon_applies BOOLEAN NOT NULL,
    goods_paid_minor BIGINT NULL,
    KEY idx_return_line_order_merchant (order_id, merchant_id, order_detail_id),
    CONSTRAINT chk_return_line_evidence CHECK (purchased_quantity > 0 AND gross_minor >= 0
        AND (goods_paid_minor IS NULL OR (goods_paid_minor >= 0 AND goods_paid_minor <= gross_minor)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
