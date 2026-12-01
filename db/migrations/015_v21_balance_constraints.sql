-- Tighten the wallet balance domain only after the runner proves existing values are valid.
-- Existing NULL/negative balances are never silently rewritten.

ALTER TABLE `user` MODIFY COLUMN balance INT NOT NULL DEFAULT 0;

SET @has_balance_check = (SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='user' AND constraint_name='ck_user_balance_nonnegative');
SET @ddl = IF(@has_balance_check=0,
  'ALTER TABLE `user` ADD CONSTRAINT ck_user_balance_nonnegative CHECK (balance >= 0)', 'SELECT 1');
PREPARE user_balance_check_stmt FROM @ddl;
EXECUTE user_balance_check_stmt;
DEALLOCATE PREPARE user_balance_check_stmt;
