-- Extend the immutable wallet ledger to cover wallet-funded AI Credits purchases.
-- Payment/credit purchase rows remain debits; this does not create wallet funds.

SET @has_balance_operation_check = (
  SELECT COUNT(*) FROM information_schema.table_constraints
  WHERE table_schema=DATABASE() AND table_name='user_balance_ledger'
    AND constraint_name='ck_balance_operation' AND constraint_type='CHECK'
);
SET @ddl = IF(@has_balance_operation_check > 0,
  'ALTER TABLE user_balance_ledger DROP CHECK ck_balance_operation', 'SELECT 1');
PREPARE balance_operation_check_stmt FROM @ddl;
EXECUTE balance_operation_check_stmt;
DEALLOCATE PREPARE balance_operation_check_stmt;

ALTER TABLE user_balance_ledger ADD CONSTRAINT ck_balance_operation CHECK (
    (operation_type='OPENING' AND delta=0 AND amount=after_balance AND before_balance=after_balance
        AND pay_order_id IS NULL AND original_ledger_id IS NULL)
    OR (operation_type='DEBIT' AND amount>0 AND delta=-amount
        AND pay_order_id IS NOT NULL AND original_ledger_id IS NULL)
    OR (operation_type='CREDIT_PURCHASE' AND amount>0 AND delta=-amount
        AND pay_order_id IS NULL AND original_ledger_id IS NULL)
    OR (operation_type='REFUND' AND amount>0 AND delta=amount
        AND pay_order_id IS NOT NULL AND original_ledger_id IS NOT NULL)
    OR (operation_type='RECHARGE' AND amount>0 AND delta=amount
        AND pay_order_id IS NULL AND original_ledger_id IS NULL)
);
