-- Persist balance-payment evidence and bounded reconciliation state on the single payment main order.
-- Existing rows default to LEGACY_UNVERIFIED; no historical debit is inferred.

SET @has_pay_ledger_entry = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND column_name='ledger_entry_id');
SET @ddl = IF(@has_pay_ledger_entry=0,
  'ALTER TABLE pay_order ADD COLUMN ledger_entry_id BIGINT NULL', 'SELECT 1');
PREPARE pay_reconcile_column_stmt FROM @ddl;
EXECUTE pay_reconcile_column_stmt;
DEALLOCATE PREPARE pay_reconcile_column_stmt;

SET @has_balance_evidence = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND column_name='balance_evidence');
SET @ddl = IF(@has_balance_evidence=0,
  'ALTER TABLE pay_order ADD COLUMN balance_evidence VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT ''LEGACY_UNVERIFIED''', 'SELECT 1');
PREPARE pay_reconcile_column_stmt FROM @ddl;
EXECUTE pay_reconcile_column_stmt;
DEALLOCATE PREPARE pay_reconcile_column_stmt;

SET @has_reconcile_after = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND column_name='reconcile_after');
SET @ddl = IF(@has_reconcile_after=0,
  'ALTER TABLE pay_order ADD COLUMN reconcile_after DATETIME(6) NULL', 'SELECT 1');
PREPARE pay_reconcile_column_stmt FROM @ddl;
EXECUTE pay_reconcile_column_stmt;
DEALLOCATE PREPARE pay_reconcile_column_stmt;

SET @has_reconcile_attempts = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND column_name='reconcile_attempts');
SET @ddl = IF(@has_reconcile_attempts=0,
  'ALTER TABLE pay_order ADD COLUMN reconcile_attempts INT NOT NULL DEFAULT 0', 'SELECT 1');
PREPARE pay_reconcile_column_stmt FROM @ddl;
EXECUTE pay_reconcile_column_stmt;
DEALLOCATE PREPARE pay_reconcile_column_stmt;

SET @has_order_notified = (SELECT COUNT(*) FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND column_name='order_notified_at');
SET @ddl = IF(@has_order_notified=0,
  'ALTER TABLE pay_order ADD COLUMN order_notified_at DATETIME(6) NULL', 'SELECT 1');
PREPARE pay_reconcile_column_stmt FROM @ddl;
EXECUTE pay_reconcile_column_stmt;
DEALLOCATE PREPARE pay_reconcile_column_stmt;

SET @has_pay_business_unique = (SELECT COUNT(*) FROM information_schema.statistics
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND index_name='uk_pay_business_order');
SET @ddl = IF(@has_pay_business_unique=0,
  'ALTER TABLE pay_order ADD UNIQUE KEY uk_pay_business_order (biz_order_no)', 'SELECT 1');
PREPARE pay_reconcile_index_stmt FROM @ddl;
EXECUTE pay_reconcile_index_stmt;
DEALLOCATE PREPARE pay_reconcile_index_stmt;

SET @has_pay_reconcile_index = (SELECT COUNT(*) FROM information_schema.statistics
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND index_name='idx_pay_reconcile');
SET @ddl = IF(@has_pay_reconcile_index=0,
  'ALTER TABLE pay_order ADD KEY idx_pay_reconcile (status,reconcile_after,id)', 'SELECT 1');
PREPARE pay_reconcile_index_stmt FROM @ddl;
EXECUTE pay_reconcile_index_stmt;
DEALLOCATE PREPARE pay_reconcile_index_stmt;

ALTER TABLE pay_order MODIFY COLUMN status TINYINT NOT NULL;

SET @has_status_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND constraint_name='ck_pay_status_range');
SET @ddl = IF(@has_status_check=0,
  'ALTER TABLE pay_order ADD CONSTRAINT ck_pay_status_range CHECK (status BETWEEN 0 AND 5)', 'SELECT 1');
PREPARE pay_reconcile_check_stmt FROM @ddl;
EXECUTE pay_reconcile_check_stmt;
DEALLOCATE PREPARE pay_reconcile_check_stmt;

SET @has_reconcile_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND constraint_name='ck_pay_reconcile_attempts');
SET @ddl = IF(@has_reconcile_check=0,
  'ALTER TABLE pay_order ADD CONSTRAINT ck_pay_reconcile_attempts CHECK (reconcile_attempts >= 0)', 'SELECT 1');
PREPARE pay_reconcile_check_stmt FROM @ddl;
EXECUTE pay_reconcile_check_stmt;
DEALLOCATE PREPARE pay_reconcile_check_stmt;

SET @has_evidence_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='pay_order' AND constraint_name='ck_pay_balance_evidence');
SET @ddl = IF(@has_evidence_check=0,
  'ALTER TABLE pay_order ADD CONSTRAINT ck_pay_balance_evidence CHECK (balance_evidence IN (''NONE'',''CONFIRMED'',''LEGACY_UNVERIFIED''))', 'SELECT 1');
PREPARE pay_reconcile_check_stmt FROM @ddl;
EXECUTE pay_reconcile_check_stmt;
DEALLOCATE PREPARE pay_reconcile_check_stmt;
