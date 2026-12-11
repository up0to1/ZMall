-- hm-social. Preserve existing reviews without guessing historical SKU/line ownership.
ALTER TABLE `comment`
  ADD COLUMN order_detail_id BIGINT NULL,
  ADD COLUMN merchant_id BIGINT NULL,
  ADD COLUMN sku_id BIGINT NULL,
  ADD COLUMN item_name VARCHAR(256) NULL,
  ADD UNIQUE KEY uk_comment_order_detail (order_detail_id),
  ADD KEY idx_comment_merchant (merchant_id, create_time);

-- Each uploaded object is bound to its uploader and at most one review.
CREATE TABLE IF NOT EXISTS comment_upload (
  path_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL PRIMARY KEY,
  path VARCHAR(512) NOT NULL,
  user_id BIGINT NOT NULL,
  comment_id BIGINT NULL,
  create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  KEY idx_comment_upload_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
