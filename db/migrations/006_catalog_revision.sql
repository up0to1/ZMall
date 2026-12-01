-- Additive item-service migration; preserves quantities, SKU identity and order history.
-- Requires 20261014_01_sku_inventory.sql. Apply only through the approved release gate.
SET @has_catalog_revision = (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'item' AND column_name = 'catalog_revision'
);
SET @add_catalog_revision = IF(@has_catalog_revision = 0,
    'ALTER TABLE item ADD COLUMN catalog_revision BIGINT NOT NULL DEFAULT 0', 'SELECT 1');
PREPARE catalog_migration_statement FROM @add_catalog_revision;
EXECUTE catalog_migration_statement;
DEALLOCATE PREPARE catalog_migration_statement;

INSERT IGNORE INTO inventory_schema_version(version) VALUES ('20261016_01_catalog_revision');
