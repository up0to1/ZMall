CREATE TABLE IF NOT EXISTS cart_outfit_receipt (
    user_id BIGINT NOT NULL,
    record_id BIGINT NOT NULL,
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (user_id,record_id)
) ENGINE=InnoDB;
