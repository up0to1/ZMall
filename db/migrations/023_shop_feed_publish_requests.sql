CREATE TABLE IF NOT EXISTS shop_feed_publish_request (
    shop_id BIGINT NOT NULL,
    request_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    payload_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    feed_id BIGINT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (shop_id, request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
