-- Replace the constraint in one atomic ALTER. Preserve all existing operation types.
ALTER TABLE user_balance_ledger DROP CHECK ck_balance_operation,
ADD CONSTRAINT ck_balance_operation CHECK (
    (operation_type='OPENING' AND delta=0 AND amount=after_balance AND before_balance=after_balance
        AND pay_order_id IS NULL AND original_ledger_id IS NULL)
    OR (operation_type='DEBIT' AND amount>0 AND delta=-amount AND pay_order_id IS NOT NULL AND original_ledger_id IS NULL)
    OR (operation_type IN ('CREDIT_PURCHASE','FREIGHT_OUT') AND amount>0 AND delta=-amount
        AND pay_order_id IS NULL AND original_ledger_id IS NULL)
    OR (operation_type='REFUND' AND amount>0 AND delta=amount AND pay_order_id IS NOT NULL AND original_ledger_id IS NOT NULL)
    OR (operation_type IN ('RECHARGE','FREIGHT_IN') AND amount>0 AND delta=amount
        AND pay_order_id IS NULL AND original_ledger_id IS NULL)
);
