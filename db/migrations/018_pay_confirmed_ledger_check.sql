-- A successful wallet payment must be backed by a user-service ledger entry.
SET @has_confirmed_ledger_check = (
  SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='pay_order'
    AND constraint_name='ck_pay_confirmed_ledger' AND constraint_type='CHECK'
);
SET @ddl = IF(@has_confirmed_ledger_check > 0,
  'ALTER TABLE pay_order DROP CHECK ck_pay_confirmed_ledger', 'SELECT 1');
PREPARE pay_confirmed_ledger_check_stmt FROM @ddl;
EXECUTE pay_confirmed_ledger_check_stmt;
DEALLOCATE PREPARE pay_confirmed_ledger_check_stmt;

ALTER TABLE pay_order ADD CONSTRAINT ck_pay_confirmed_ledger
  CHECK (balance_evidence <> 'CONFIRMED' OR ledger_entry_id IS NOT NULL);
