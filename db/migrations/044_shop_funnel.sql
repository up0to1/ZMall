-- hm-item. One logged-in buyer/product observation per store and calendar day.
-- Buyer keys are store-scoped pseudonyms and are never returned by the API.
CREATE TABLE IF NOT EXISTS shop_funnel (
    merchant_id BIGINT NOT NULL,
    item_id BIGINT NOT NULL,
    buyer_key BINARY(32) NOT NULL,
    view_day DATE NOT NULL,
    viewed_at DATETIME NOT NULL,
    carted_at DATETIME NULL,
    PRIMARY KEY (merchant_id, item_id, buyer_key, view_day),
    KEY idx_shop_funnel_window (merchant_id, view_day),
    KEY idx_shop_funnel_expiry (view_day)
) ENGINE=InnoDB;
