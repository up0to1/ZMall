SET @inventory_mode_ddl = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
            WHERE table_schema = DATABASE() AND table_name = 'order' AND column_name = 'inventory_mode'),
    'SELECT 1',
    'ALTER TABLE `order` ADD COLUMN inventory_mode ENUM(''LEGACY'',''SKU'') NOT NULL DEFAULT ''LEGACY'''
);
PREPARE inventory_mode_stmt FROM @inventory_mode_ddl;
EXECUTE inventory_mode_stmt;
DEALLOCATE PREPARE inventory_mode_stmt;

UPDATE `order` o INNER JOIN sku_order_inventory s ON s.order_id = o.id
SET o.inventory_mode = 'SKU'
WHERE o.inventory_mode = 'LEGACY';
