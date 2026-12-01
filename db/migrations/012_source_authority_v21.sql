-- Additive v2.1 source-authority and balance-ledger schema for hm-user.
-- Preserves the platform's existing account/shop ownership model. No historical
-- authority, balance, or payment rows are synthesized by this migration.

SET @has_authority_version = (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'user' AND column_name = 'authority_version'
);
SET @add_authority_version = IF(@has_authority_version = 0,
    'ALTER TABLE `user` ADD COLUMN authority_version BIGINT NOT NULL DEFAULT 1 CHECK (authority_version > 0)', 'SELECT 1');
PREPARE source_authority_statement FROM @add_authority_version;
EXECUTE source_authority_statement;
DEALLOCATE PREPARE source_authority_statement;

CREATE TABLE IF NOT EXISTS `source_auth_decision_audit` (
    `decision_id` CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `client_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `subject_user_id` BIGINT NOT NULL,
    `source_instance_id` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `resource_type` VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `resource_id` VARCHAR(128) NULL,
    `resolved_resource_id` VARCHAR(128) NULL,
    `capability` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `purpose` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `requested_fields` JSON NOT NULL,
    `authorized_store_ids` JSON NULL,
    `decision` ENUM('ALLOW','DENY') NOT NULL,
    `reason_code` VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `account_version` BIGINT NOT NULL DEFAULT 0,
    `assignment_version` BIGINT NOT NULL DEFAULT 0,
    `policy_version` BIGINT NOT NULL DEFAULT 0,
    `correlation_id` VARCHAR(128) NULL,
    `checked_at` DATETIME(6) NOT NULL,
    PRIMARY KEY (`decision_id`),
    KEY `idx_source_auth_audit_subject_time` (`subject_user_id`, `checked_at`),
    KEY `idx_source_auth_audit_store_time` (`source_instance_id`, `resolved_resource_id`, `checked_at`),
    CONSTRAINT `ck_source_auth_store_range` CHECK
        (`authorized_store_ids` IS NULL OR JSON_TYPE(`authorized_store_ids`)='ARRAY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `source_auth_nonce` (
    `client_id` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `nonce` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `expires_at` DATETIME(6) NOT NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (`client_id`, `nonce`),
    KEY `idx_source_auth_nonce_expiry` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `source_authority_change_audit` (
    `change_id` BIGINT NOT NULL AUTO_INCREMENT,
    `actor_user_id` BIGINT NULL,
    `action` VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `target_user_id` BIGINT NOT NULL,
    `source_instance_id` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `reason_ref` VARCHAR(128) NOT NULL,
    `details_json` JSON NOT NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (`change_id`),
    KEY `idx_source_authority_change_target` (`target_user_id`, `created_at`),
    KEY `idx_source_authority_change_actor` (`actor_user_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `source_platform_bootstrap_state` (
    `bootstrap_key` TINYINT NOT NULL,
    `user_id` BIGINT NOT NULL,
    `source_instance_id` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `reason_ref` VARCHAR(128) NOT NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    PRIMARY KEY (`bootstrap_key`),
    CONSTRAINT `ck_source_platform_bootstrap_singleton` CHECK (`bootstrap_key`=1),
    CONSTRAINT `fk_source_platform_bootstrap_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `source_platform_operator` (
    `user_id` BIGINT NOT NULL,
    `status` ENUM('ACTIVE','REVOKED') NOT NULL DEFAULT 'ACTIVE',
    `operator_version` BIGINT NOT NULL DEFAULT 1,
    `granted_by_user_id` BIGINT NULL,
    `reason_ref` VARCHAR(128) NOT NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `revoked_at` DATETIME(6) NULL,
    PRIMARY KEY (`user_id`),
    CONSTRAINT `fk_source_platform_operator_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `source_platform_capability_grant` (
    `grant_id` BIGINT NOT NULL AUTO_INCREMENT,
    `operator_user_id` BIGINT NOT NULL,
    `source_instance_id` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `capability` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `allowed_purposes` JSON NOT NULL,
    `allowed_fields` JSON NOT NULL,
    `allowed_store_ids` JSON NOT NULL,
    `status` ENUM('ACTIVE','REVOKED') NOT NULL DEFAULT 'ACTIVE',
    `active_grant_slot` TINYINT GENERATED ALWAYS AS
        (CASE WHEN `status`='ACTIVE' THEN 1 ELSE NULL END) STORED,
    `policy_version` BIGINT NOT NULL DEFAULT 1,
    `granted_by_user_id` BIGINT NULL,
    `reason_ref` VARCHAR(128) NOT NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `revoked_at` DATETIME(6) NULL,
    PRIMARY KEY (`grant_id`),
    UNIQUE KEY `uk_operator_platform_capability_active`
        (`operator_user_id`, `source_instance_id`, `capability`, `active_grant_slot`),
    CONSTRAINT `fk_source_platform_capability_operator` FOREIGN KEY (`operator_user_id`)
        REFERENCES `source_platform_operator` (`user_id`),
    CONSTRAINT `ck_source_platform_store_range` CHECK (JSON_TYPE(`allowed_store_ids`)='ARRAY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `source_store_delegation` (
    `delegation_id` BIGINT NOT NULL AUTO_INCREMENT,
    `source_instance_id` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `store_id` VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
    `operator_user_id` BIGINT NOT NULL,
    `capability` VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `allowed_purposes` JSON NOT NULL,
    `allowed_fields` JSON NOT NULL,
    `status` ENUM('ACTIVE','REVOKED') NOT NULL DEFAULT 'ACTIVE',
    `active_delegation_slot` TINYINT GENERATED ALWAYS AS
        (CASE WHEN `status`='ACTIVE' THEN 1 ELSE NULL END) STORED,
    `delegation_version` BIGINT NOT NULL DEFAULT 1,
    `policy_version` BIGINT NOT NULL DEFAULT 1,
    `approval_ref` VARCHAR(128) NOT NULL,
    `expires_at` DATETIME(6) NOT NULL,
    `granted_by_user_id` BIGINT NOT NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `revoked_at` DATETIME(6) NULL,
    PRIMARY KEY (`delegation_id`),
    UNIQUE KEY `uk_operator_store_capability_active`
        (`operator_user_id`, `source_instance_id`, `store_id`, `capability`, `active_delegation_slot`),
    KEY `idx_delegation_expiry` (`status`, `expires_at`),
    CONSTRAINT `fk_source_store_delegation_operator` FOREIGN KEY (`operator_user_id`)
        REFERENCES `source_platform_operator` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS `user_balance_ledger` (
    `id` BIGINT NOT NULL AUTO_INCREMENT,
    `user_id` BIGINT NOT NULL,
    `business_key` VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `operation_type` VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `pay_order_id` BIGINT NULL,
    `original_ledger_id` BIGINT NULL,
    `amount` BIGINT NOT NULL,
    `delta` BIGINT NOT NULL,
    `before_balance` BIGINT NOT NULL,
    `after_balance` BIGINT NOT NULL,
    `request_hash` CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    `actor_user_id` BIGINT NULL,
    `correlation_id` VARCHAR(128) NULL,
    `created_at` DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    `debit_payment_slot` BIGINT GENERATED ALWAYS AS
        (CASE WHEN `operation_type`='DEBIT' THEN `pay_order_id` ELSE NULL END) STORED,
    `opening_user_slot` BIGINT GENERATED ALWAYS AS
        (CASE WHEN `operation_type`='OPENING' THEN `user_id` ELSE NULL END) STORED,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_balance_business_key` (`business_key`),
    UNIQUE KEY `uk_balance_one_debit` (`debit_payment_slot`),
    UNIQUE KEY `uk_balance_one_opening` (`opening_user_slot`),
    KEY `idx_balance_user_time` (`user_id`, `created_at`, `id`),
    KEY `idx_balance_original` (`original_ledger_id`),
    KEY `idx_balance_payment` (`pay_order_id`, `operation_type`),
    CONSTRAINT `fk_balance_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`),
    CONSTRAINT `fk_balance_original` FOREIGN KEY (`original_ledger_id`) REFERENCES `user_balance_ledger` (`id`),
    CONSTRAINT `ck_balance_values` CHECK
        (`amount`>=0 AND `before_balance`>=0 AND `after_balance`>=0 AND `after_balance`=`before_balance`+`delta`),
    CONSTRAINT `ck_balance_operation` CHECK (
        (`operation_type`='OPENING' AND `delta`=0 AND `amount`=`after_balance`
            AND `before_balance`=`after_balance` AND `pay_order_id` IS NULL AND `original_ledger_id` IS NULL)
        OR (`operation_type`='DEBIT' AND `amount`>0 AND `delta`=-`amount`
            AND `pay_order_id` IS NOT NULL AND `original_ledger_id` IS NULL)
        OR (`operation_type`='REFUND' AND `amount`>0 AND `delta`=`amount`
            AND `pay_order_id` IS NOT NULL AND `original_ledger_id` IS NOT NULL)
        OR (`operation_type`='RECHARGE' AND `amount`>0 AND `delta`=`amount`
            AND `pay_order_id` IS NULL AND `original_ledger_id` IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
