-- v2.1 inventory actor/confirmation context and monotonic revision constraints.
-- Historical operations remain LEGACY; this migration never invents an actor or confirmation.

SET @has_catalog_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='item' AND constraint_name='ck_item_catalog_revision');
SET @ddl = IF(@has_catalog_check=0,
  'ALTER TABLE item ADD CONSTRAINT ck_item_catalog_revision CHECK (catalog_revision >= 0)', 'SELECT 1');
PREPARE v21_item_check_stmt FROM @ddl;
EXECUTE v21_item_check_stmt;
DEALLOCATE PREPARE v21_item_check_stmt;

SET @has_sku_revision_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='sku' AND constraint_name='ck_sku_revision');
SET @ddl = IF(@has_sku_revision_check=0,
  'ALTER TABLE sku ADD CONSTRAINT ck_sku_revision CHECK (revision >= 0)', 'SELECT 1');
PREPARE v21_sku_check_stmt FROM @ddl;
EXECUTE v21_sku_check_stmt;
DEALLOCATE PREPARE v21_sku_check_stmt;

SET @has_actor_user_id = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND column_name='actor_user_id');
SET @ddl = IF(@has_actor_user_id=0,
  'ALTER TABLE inventory_operation ADD COLUMN actor_user_id BIGINT NULL', 'SELECT 1');
PREPARE v21_inventory_column_stmt FROM @ddl;
EXECUTE v21_inventory_column_stmt;
DEALLOCATE PREPARE v21_inventory_column_stmt;

SET @has_request_origin = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND column_name='request_origin');
SET @ddl = IF(@has_request_origin=0,
  'ALTER TABLE inventory_operation ADD COLUMN request_origin VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT ''LEGACY''', 'SELECT 1');
PREPARE v21_inventory_column_stmt FROM @ddl;
EXECUTE v21_inventory_column_stmt;
DEALLOCATE PREPARE v21_inventory_column_stmt;

SET @has_origin_client_id = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND column_name='origin_client_id');
SET @ddl = IF(@has_origin_client_id=0,
  'ALTER TABLE inventory_operation ADD COLUMN origin_client_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL', 'SELECT 1');
PREPARE v21_inventory_column_stmt FROM @ddl;
EXECUTE v21_inventory_column_stmt;
DEALLOCATE PREPARE v21_inventory_column_stmt;

SET @has_confirmation_id = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND column_name='confirmation_id');
SET @ddl = IF(@has_confirmation_id=0,
  'ALTER TABLE inventory_operation ADD COLUMN confirmation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL', 'SELECT 1');
PREPARE v21_inventory_column_stmt FROM @ddl;
EXECUTE v21_inventory_column_stmt;
DEALLOCATE PREPARE v21_inventory_column_stmt;

SET @has_confirmation_hash = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND column_name='confirmation_hash');
SET @ddl = IF(@has_confirmation_hash=0,
  'ALTER TABLE inventory_operation ADD COLUMN confirmation_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL', 'SELECT 1');
PREPARE v21_inventory_column_stmt FROM @ddl;
EXECUTE v21_inventory_column_stmt;
DEALLOCATE PREPARE v21_inventory_column_stmt;

SET @has_reason_code = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND column_name='reason_code');
SET @ddl = IF(@has_reason_code=0,
  'ALTER TABLE inventory_operation ADD COLUMN reason_code VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NULL', 'SELECT 1');
PREPARE v21_inventory_column_stmt FROM @ddl;
EXECUTE v21_inventory_column_stmt;
DEALLOCATE PREPARE v21_inventory_column_stmt;

SET @has_reason_text = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND column_name='reason_text');
SET @ddl = IF(@has_reason_text=0,
  'ALTER TABLE inventory_operation ADD COLUMN reason_text VARCHAR(256) NULL', 'SELECT 1');
PREPARE v21_inventory_column_stmt FROM @ddl;
EXECUTE v21_inventory_column_stmt;
DEALLOCATE PREPARE v21_inventory_column_stmt;

SET @has_confirmation_index = (SELECT COUNT(*) FROM information_schema.statistics
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND index_name='uk_inventory_confirmation');
SET @ddl = IF(@has_confirmation_index=0,
  'ALTER TABLE inventory_operation ADD UNIQUE KEY uk_inventory_confirmation (confirmation_id)', 'SELECT 1');
PREPARE v21_inventory_index_stmt FROM @ddl;
EXECUTE v21_inventory_index_stmt;
DEALLOCATE PREPARE v21_inventory_index_stmt;

SET @has_actor_index = (SELECT COUNT(*) FROM information_schema.statistics
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND index_name='idx_inventory_actor_time');
SET @ddl = IF(@has_actor_index=0,
  'ALTER TABLE inventory_operation ADD KEY idx_inventory_actor_time (actor_user_id,created_at,id)', 'SELECT 1');
PREPARE v21_inventory_index_stmt FROM @ddl;
EXECUTE v21_inventory_index_stmt;
DEALLOCATE PREPARE v21_inventory_index_stmt;

SET @has_origin_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND constraint_name='ck_inventory_origin');
SET @ddl = IF(@has_origin_check=0,
  'ALTER TABLE inventory_operation ADD CONSTRAINT ck_inventory_origin CHECK (request_origin IN (''LEGACY'',''ZMALL_UI'',''MALLWORK_AGENT'',''SYSTEM''))', 'SELECT 1');
PREPARE v21_inventory_check_stmt FROM @ddl;
EXECUTE v21_inventory_check_stmt;
DEALLOCATE PREPARE v21_inventory_check_stmt;

SET @has_agent_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND constraint_name='ck_inventory_agent_confirmation');
SET @ddl = IF(@has_agent_check=0,
  'ALTER TABLE inventory_operation ADD CONSTRAINT ck_inventory_agent_confirmation CHECK (request_origin <> ''MALLWORK_AGENT'' OR (actor_user_id IS NOT NULL AND origin_client_id IS NOT NULL AND confirmation_id IS NOT NULL AND confirmation_hash IS NOT NULL))', 'SELECT 1');
PREPARE v21_inventory_check_stmt FROM @ddl;
EXECUTE v21_inventory_check_stmt;
DEALLOCATE PREPARE v21_inventory_check_stmt;

SET @has_reason_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='inventory_operation' AND constraint_name='ck_inventory_manual_reason');
SET @ddl = IF(@has_reason_check=0,
  'ALTER TABLE inventory_operation ADD CONSTRAINT ck_inventory_manual_reason CHECK (request_origin NOT IN (''ZMALL_UI'',''MALLWORK_AGENT'') OR operation_type NOT IN (''ADJUST'',''RECEIVE'') OR (actor_user_id IS NOT NULL AND reason_code IS NOT NULL))', 'SELECT 1');
PREPARE v21_inventory_check_stmt FROM @ddl;
EXECUTE v21_inventory_check_stmt;
DEALLOCATE PREPARE v21_inventory_check_stmt;
