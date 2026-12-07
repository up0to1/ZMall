CREATE TABLE recommendation_business_outbox (
    fact_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    payload MEDIUMTEXT NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    KEY business_due(state,created_at)
) ENGINE=InnoDB;
