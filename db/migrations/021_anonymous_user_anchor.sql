-- Keep the user foreign key on financial ledger rows while replacing deleted users with ID 0.
-- This frozen, data-free row is a technical referential anchor, not a login account.
-- Real users still have at most one OPENING entry; anonymous ID 0 may aggregate many retained entries.
ALTER TABLE `user_balance_ledger`
  DROP INDEX `uk_balance_one_opening`,
  DROP COLUMN `opening_user_slot`,
  ADD COLUMN `opening_user_slot` BIGINT GENERATED ALWAYS AS
    (CASE WHEN `operation_type`='OPENING' AND `user_id`>0 THEN `user_id` ELSE NULL END) STORED
    AFTER `debit_payment_slot`,
  ADD UNIQUE KEY `uk_balance_one_opening` (`opening_user_slot`);

SET @codex_previous_sql_mode = @@SESSION.sql_mode;
SET SESSION sql_mode = IF(
  FIND_IN_SET('NO_AUTO_VALUE_ON_ZERO', @@SESSION.sql_mode) > 0,
  @@SESSION.sql_mode,
  CONCAT_WS(',', NULLIF(@@SESSION.sql_mode, ''), 'NO_AUTO_VALUE_ON_ZERO')
);

INSERT INTO `user` (`id`, `username`, `password`, `phone`, `create_time`, `update_time`, `status`, `balance`, `role`)
SELECT 0, '__account_erasure__', '!DISABLED_ANONYMOUS_ACCOUNT!', NULL,
       UTC_TIMESTAMP(), UTC_TIMESTAMP(), 0, 0, 1
WHERE NOT EXISTS (SELECT 1 FROM `user` WHERE `id` = 0);

SET SESSION sql_mode = @codex_previous_sql_mode;
