-- Existing ordinary products need a version before the SKU detail cache can serve them.
-- Keep any versions already written by catalog changes and inventory operations.
INSERT IGNORE INTO item_detail_cache_state (item_id, version_token)
SELECT id, UUID() FROM item WHERE item_type = 1;
