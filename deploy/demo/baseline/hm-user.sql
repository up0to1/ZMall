CREATE TABLE `address` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` bigint DEFAULT NULL COMMENT '用户ID',
  `province` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '省',
  `city` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '市',
  `town` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '县/区',
  `mobile` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '手机',
  `street` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '详细地址',
  `contact` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '联系人',
  `is_default` tinyint DEFAULT '0' COMMENT '是否是默认 1默认 0否',
  `notes` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '备注',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `user_id` (`user_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT;

CREATE TABLE `ai_credits_account` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `free_credits` int NOT NULL DEFAULT '0' COMMENT '赠送 credits 当前余额（与 Redis ai:credits:free:{userId} Hash value 之和一致）',
  `paid_credits` int NOT NULL DEFAULT '0' COMMENT '充值 credits 当前余额（永久有效，与 Redis ai:credits:paid:{userId} 一致）',
  `total_gifted` int NOT NULL DEFAULT '0' COMMENT '累计赠送 credits（含已过期已消耗）',
  `total_recharged` int NOT NULL DEFAULT '0' COMMENT '累计充值 credits',
  `total_consumed` int NOT NULL DEFAULT '0' COMMENT '累计确认消耗 credits（confirm 后累加）',
  `total_rolled_back` int NOT NULL DEFAULT '0' COMMENT '累计回滚 credits（rollback 后累加）',
  `total_awarded` int NOT NULL DEFAULT '0' COMMENT '累计激励奖励 credits',
  `first_gift_received` tinyint NOT NULL DEFAULT '0' COMMENT '是否已领取首次赠送：1=是 0=否（用于前端弹窗提示）',
  `status` tinyint NOT NULL DEFAULT '1' COMMENT '状态：1=正常 2=冻结',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_user_id` (`user_id`) USING BTREE,
  KEY `idx_status` (`status`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='AI Credits 账户表（v3 积分制）';

CREATE TABLE `ai_credits_recharge` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `amount_fen` int NOT NULL COMMENT '充值金额（分），1 元 = 100 分',
  `credits` int NOT NULL COMMENT '充值 credits 数',
  `pay_order_no` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '支付订单号（幂等校验用，唯一索引）',
  `package_id` tinyint DEFAULT NULL COMMENT '套餐标识：1=10元50credits / 2=20元110credits / 3=50元300credits / 4=100元650credits',
  `status` tinyint NOT NULL DEFAULT '1' COMMENT '状态：1=成功 2=失败',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_pay_order_no` (`pay_order_no`) USING BTREE,
  KEY `idx_user_id` (`user_id`,`status`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='AI Credits 充值记录表（v3 积分制）';

CREATE TABLE `mallwork_auth_session` (
  `session_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `client_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `source_instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `user_id` bigint NOT NULL,
  `role` int NOT NULL,
  `account_version` bigint NOT NULL,
  `password_version` char(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `access_hash` char(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `refresh_hash` char(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `access_expires_at` datetime(6) NOT NULL,
  `refresh_expires_at` datetime(6) NOT NULL,
  `device_label` varchar(128) NOT NULL,
  `remember_me` tinyint(1) NOT NULL,
  `created_at` datetime(6) NOT NULL,
  `revoked` tinyint NOT NULL DEFAULT '0',
  PRIMARY KEY (`session_id`),
  KEY `idx_mallwork_auth_owner` (`client_id`,`user_id`),
  KEY `idx_mallwork_auth_expiry` (`refresh_expires_at`),
  CONSTRAINT `ck_mallwork_auth_absolute` CHECK ((`refresh_expires_at` <= (`created_at` + interval 7 day))),
  CONSTRAINT `ck_mallwork_auth_access` CHECK ((`access_expires_at` <= `refresh_expires_at`)),
  CONSTRAINT `ck_mallwork_auth_role` CHECK ((`role` in (1,2,3)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `mallwork_auth_used_refresh` (
  `session_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `token_hash` char(43) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  PRIMARY KEY (`session_id`,`token_hash`),
  CONSTRAINT `fk_mallwork_auth_used_session` FOREIGN KEY (`session_id`) REFERENCES `mallwork_auth_session` (`session_id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `recommendation_source_consent` (
  `instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `user_id` bigint NOT NULL,
  `store_id` bigint NOT NULL,
  `consent_active` tinyint(1) NOT NULL DEFAULT '0',
  `revision` bigint NOT NULL DEFAULT '0',
  `policy_version` varchar(64) COLLATE utf8mb4_general_ci NOT NULL,
  `updated_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`instance_id`,`user_id`,`store_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `recommendation_source_outbox` (
  `event_id` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `user_id` bigint NOT NULL,
  `store_id` bigint NOT NULL,
  `consent_revision` bigint NOT NULL,
  `merchant_user_id` bigint NOT NULL,
  `payload` text COLLATE utf8mb4_general_ci NOT NULL,
  `state` varchar(24) COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PENDING',
  `attempts` int NOT NULL DEFAULT '0',
  `next_attempt_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`event_id`),
  KEY `recommendation_source_due` (`instance_id`,`state`,`next_attempt_at`),
  KEY `recommendation_source_subject` (`instance_id`,`user_id`,`store_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `recommendation_source_sync` (
  `instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `user_id` bigint NOT NULL,
  `client_id` varchar(128) COLLATE utf8mb4_general_ci NOT NULL,
  `buyer_id` varchar(128) COLLATE utf8mb4_general_ci NOT NULL,
  `revision` bigint NOT NULL DEFAULT '0',
  `active` tinyint(1) NOT NULL DEFAULT '0',
  `revoke_pending` tinyint(1) NOT NULL DEFAULT '0',
  `account_version` bigint DEFAULT NULL,
  `account_role` int DEFAULT NULL,
  `password_version` varchar(43) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  PRIMARY KEY (`instance_id`,`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `source_auth_decision_audit` (
  `decision_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `client_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `subject_user_id` bigint NOT NULL,
  `source_instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `resource_type` varchar(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `resource_id` varchar(128) DEFAULT NULL,
  `resolved_resource_id` varchar(128) DEFAULT NULL,
  `capability` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `purpose` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `requested_fields` json NOT NULL,
  `authorized_store_ids` json DEFAULT NULL,
  `decision` enum('ALLOW','DENY') NOT NULL,
  `reason_code` varchar(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `account_version` bigint NOT NULL DEFAULT '0',
  `assignment_version` bigint NOT NULL DEFAULT '0',
  `policy_version` bigint NOT NULL DEFAULT '0',
  `correlation_id` varchar(128) DEFAULT NULL,
  `checked_at` datetime(6) NOT NULL,
  PRIMARY KEY (`decision_id`),
  KEY `idx_source_auth_audit_subject_time` (`subject_user_id`,`checked_at`),
  KEY `idx_source_auth_audit_store_time` (`source_instance_id`,`resolved_resource_id`,`checked_at`),
  CONSTRAINT `ck_source_auth_store_range` CHECK (((`authorized_store_ids` is null) or (json_type(`authorized_store_ids`) = _utf8mb4'ARRAY')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `source_auth_nonce` (
  `client_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `nonce` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `expires_at` datetime(6) NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`client_id`,`nonce`),
  KEY `idx_source_auth_nonce_expiry` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `source_authority_change_audit` (
  `change_id` bigint NOT NULL AUTO_INCREMENT,
  `actor_user_id` bigint DEFAULT NULL,
  `action` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `target_user_id` bigint NOT NULL,
  `source_instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `reason_ref` varchar(128) NOT NULL,
  `details_json` json NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`change_id`),
  KEY `idx_source_authority_change_target` (`target_user_id`,`created_at`),
  KEY `idx_source_authority_change_actor` (`actor_user_id`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `source_platform_bootstrap_state` (
  `bootstrap_key` tinyint NOT NULL,
  `user_id` bigint NOT NULL,
  `source_instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `reason_ref` varchar(128) NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`bootstrap_key`),
  KEY `fk_source_platform_bootstrap_user` (`user_id`),
  CONSTRAINT `fk_source_platform_bootstrap_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`),
  CONSTRAINT `ck_source_platform_bootstrap_singleton` CHECK ((`bootstrap_key` = 1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `source_platform_capability_grant` (
  `grant_id` bigint NOT NULL AUTO_INCREMENT,
  `operator_user_id` bigint NOT NULL,
  `source_instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `capability` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `allowed_purposes` json NOT NULL,
  `allowed_fields` json NOT NULL,
  `allowed_store_ids` json NOT NULL,
  `status` enum('ACTIVE','REVOKED') NOT NULL DEFAULT 'ACTIVE',
  `active_grant_slot` tinyint GENERATED ALWAYS AS ((case when (`status` = _utf8mb4'ACTIVE') then 1 else NULL end)) STORED,
  `policy_version` bigint NOT NULL DEFAULT '1',
  `granted_by_user_id` bigint DEFAULT NULL,
  `reason_ref` varchar(128) NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `revoked_at` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`grant_id`),
  UNIQUE KEY `uk_operator_platform_capability_active` (`operator_user_id`,`source_instance_id`,`capability`,`active_grant_slot`),
  CONSTRAINT `fk_source_platform_capability_operator` FOREIGN KEY (`operator_user_id`) REFERENCES `source_platform_operator` (`user_id`),
  CONSTRAINT `ck_source_platform_store_range` CHECK ((json_type(`allowed_store_ids`) = _utf8mb4'ARRAY'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `source_platform_operator` (
  `user_id` bigint NOT NULL,
  `status` enum('ACTIVE','REVOKED') NOT NULL DEFAULT 'ACTIVE',
  `operator_version` bigint NOT NULL DEFAULT '1',
  `granted_by_user_id` bigint DEFAULT NULL,
  `reason_ref` varchar(128) NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `revoked_at` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`user_id`),
  CONSTRAINT `fk_source_platform_operator_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `source_store_delegation` (
  `delegation_id` bigint NOT NULL AUTO_INCREMENT,
  `source_instance_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `store_id` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
  `operator_user_id` bigint NOT NULL,
  `capability` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `allowed_purposes` json NOT NULL,
  `allowed_fields` json NOT NULL,
  `status` enum('ACTIVE','REVOKED') NOT NULL DEFAULT 'ACTIVE',
  `active_delegation_slot` tinyint GENERATED ALWAYS AS ((case when (`status` = _utf8mb4'ACTIVE') then 1 else NULL end)) STORED,
  `delegation_version` bigint NOT NULL DEFAULT '1',
  `policy_version` bigint NOT NULL DEFAULT '1',
  `approval_ref` varchar(128) NOT NULL,
  `expires_at` datetime(6) NOT NULL,
  `granted_by_user_id` bigint NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `revoked_at` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`delegation_id`),
  UNIQUE KEY `uk_operator_store_capability_active` (`operator_user_id`,`source_instance_id`,`store_id`,`capability`,`active_delegation_slot`),
  KEY `idx_delegation_expiry` (`status`,`expires_at`),
  CONSTRAINT `fk_source_store_delegation_operator` FOREIGN KEY (`operator_user_id`) REFERENCES `source_platform_operator` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `undo_log` (
  `branch_id` bigint NOT NULL,
  `xid` varchar(128) NOT NULL,
  `context` varchar(128) NOT NULL,
  `rollback_info` longblob NOT NULL,
  `log_status` int NOT NULL,
  `log_created` datetime(6) NOT NULL,
  `log_modified` datetime(6) NOT NULL,
  UNIQUE KEY `ux_undo_log` (`xid`,`branch_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `user` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `username` varchar(50) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '用户名',
  `password` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '密码，加密存储',
  `phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '注册手机号',
  `create_time` datetime NOT NULL COMMENT '创建时间',
  `update_time` datetime NOT NULL,
  `status` int DEFAULT '1' COMMENT '使用状态（1正常 2冻结）',
  `balance` int NOT NULL DEFAULT '0',
  `role` int NOT NULL DEFAULT '1' COMMENT '用户角色：1-普通用户 2-商家管理员 3-平台管理员（受控运维授予）',
  `authority_version` bigint NOT NULL DEFAULT '1',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `username` (`username`) USING BTREE,
  CONSTRAINT `ck_user_balance_nonnegative` CHECK ((`balance` >= 0)),
  CONSTRAINT `user_chk_1` CHECK ((`authority_version` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='用户表';

CREATE TABLE `user_balance_ledger` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` bigint NOT NULL,
  `business_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `operation_type` varchar(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `pay_order_id` bigint DEFAULT NULL,
  `original_ledger_id` bigint DEFAULT NULL,
  `amount` bigint NOT NULL,
  `delta` bigint NOT NULL,
  `before_balance` bigint NOT NULL,
  `after_balance` bigint NOT NULL,
  `request_hash` char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `actor_user_id` bigint DEFAULT NULL,
  `correlation_id` varchar(128) DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `debit_payment_slot` bigint GENERATED ALWAYS AS ((case when (`operation_type` = _ascii'DEBIT') then `pay_order_id` else NULL end)) STORED,
  `opening_user_slot` bigint GENERATED ALWAYS AS ((case when ((`operation_type` = _ascii'OPENING') and (`user_id` > 0)) then `user_id` else NULL end)) STORED,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_balance_business_key` (`business_key`),
  UNIQUE KEY `uk_balance_one_debit` (`debit_payment_slot`),
  UNIQUE KEY `uk_balance_one_opening` (`opening_user_slot`),
  KEY `idx_balance_user_time` (`user_id`,`created_at`,`id`),
  KEY `idx_balance_original` (`original_ledger_id`),
  KEY `idx_balance_payment` (`pay_order_id`,`operation_type`),
  CONSTRAINT `fk_balance_original` FOREIGN KEY (`original_ledger_id`) REFERENCES `user_balance_ledger` (`id`),
  CONSTRAINT `fk_balance_user` FOREIGN KEY (`user_id`) REFERENCES `user` (`id`),
  CONSTRAINT `ck_balance_operation` CHECK ((((`operation_type` = _utf8mb4'OPENING') and (`delta` = 0) and (`amount` = `after_balance`) and (`before_balance` = `after_balance`) and (`pay_order_id` is null) and (`original_ledger_id` is null)) or ((`operation_type` = _utf8mb4'DEBIT') and (`amount` > 0) and (`delta` = -(`amount`)) and (`pay_order_id` is not null) and (`original_ledger_id` is null)) or ((`operation_type` in (_utf8mb4'CREDIT_PURCHASE',_utf8mb4'FREIGHT_OUT')) and (`amount` > 0) and (`delta` = -(`amount`)) and (`pay_order_id` is null) and (`original_ledger_id` is null)) or ((`operation_type` = _utf8mb4'REFUND') and (`amount` > 0) and (`delta` = `amount`) and (`pay_order_id` is not null) and (`original_ledger_id` is not null)) or ((`operation_type` in (_utf8mb4'RECHARGE',_utf8mb4'FREIGHT_IN')) and (`amount` > 0) and (`delta` = `amount`) and (`pay_order_id` is null) and (`original_ledger_id` is null)))),
  CONSTRAINT `ck_balance_values` CHECK (((`amount` >= 0) and (`before_balance` >= 0) and (`after_balance` >= 0) and (`after_balance` = (`before_balance` + `delta`))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `user_body_profile` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `profile_name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '档案名称（如"2026年7月身材"）',
  `gender` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '性别：male/female',
  `height` int DEFAULT NULL COMMENT '身高(cm) 140-210',
  `weight` decimal(5,1) DEFAULT NULL COMMENT '体重(kg) 35-150',
  `shoulder_width` decimal(5,1) DEFAULT NULL COMMENT '肩宽(cm) 35-55',
  `bust` decimal(5,1) DEFAULT NULL COMMENT '胸围(cm) 70-130',
  `waist` decimal(5,1) DEFAULT NULL COMMENT '腰围(cm) 50-130',
  `hip` decimal(5,1) DEFAULT NULL COMMENT '臀围(cm) 70-140',
  `foot_length` decimal(4,1) DEFAULT NULL COMMENT '脚长(cm) 20-32',
  `foot_width` decimal(4,1) DEFAULT NULL COMMENT '脚宽(cm) 8-12',
  `head_circumference` decimal(5,1) DEFAULT NULL COMMENT '头围(cm) 50-65',
  `age_range` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '年龄段：18-25/26-35/36-45/46+',
  `body_type` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '体型：slim/standard/curvy/plus',
  `is_default` tinyint NOT NULL DEFAULT '0' COMMENT '是否默认档案：1=默认 0=普通',
  `is_active` tinyint NOT NULL DEFAULT '1' COMMENT '是否有效：1有效 0已删除',
  `measured_at` date DEFAULT NULL COMMENT '测量日期',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_user_id_active` (`user_id`,`is_active`) USING BTREE,
  KEY `idx_user_default` (`user_id`,`is_default`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='用户身体信息档案（AI 随心搭尺码推荐用）';

CREATE TABLE `user_browse_history` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `item_id` bigint NOT NULL COMMENT '商品ID（关联 item.id）',
  `shop_id` bigint DEFAULT NULL COMMENT '店铺ID（冗余，便于按店铺聚合）',
  `category` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '商品品类（冗余，上衣/下装/鞋等）',
  `view_duration` int DEFAULT '0' COMMENT '停留时长（秒），前端上报，<5s 视为误点击',
  `view_source` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '浏览来源：search（搜索）/ recommend（推荐）/ ai_outfit（AI 搭配）/ shop（店铺页）/ direct（直接访问）',
  `view_count` int NOT NULL DEFAULT '1' COMMENT '累计浏览次数（同一商品多次访问时累加）',
  `last_viewed_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最后浏览时间',
  `created_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次浏览时间',
  `updated_at` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_user_item` (`user_id`,`item_id`) USING BTREE,
  KEY `idx_user_last` (`user_id`,`last_viewed_at`) USING BTREE,
  KEY `idx_user_shop` (`user_id`,`shop_id`) USING BTREE,
  KEY `idx_last_viewed` (`last_viewed_at`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='用户浏览记录（AI 随心搭 Phase 2.5 个性化推荐数据源，2026-07-28 新增）';

CREATE TABLE `user_favorite` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `item_id` bigint NOT NULL COMMENT '商品ID（关联 item.id）',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '收藏时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_user_item` (`user_id`,`item_id`) USING BTREE,
  KEY `idx_user_id` (`user_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='用户商品收藏表';

CREATE TABLE `user_preference` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `preference_json` json DEFAULT NULL COMMENT '偏好 JSON（如 {"dislikeColors":["red"],"wantStyleTags":["通勤"],"priceRange":[200,800]}）',
  `last_updated_at` datetime DEFAULT NULL COMMENT '最近一次偏好更新时间',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_user_id` (`user_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='用户偏好持久化表（Phase 2.5）';

CREATE TABLE `user_wardrobe` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '衣橱条目ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `item_type` tinyint NOT NULL COMMENT '条目类型：1=单品模式(关联商品) 2=自定义上传(无商品关联) 3=全身穿搭自拍照片 4=AI搭配效果图(accept自动入库)',
  `item_id` bigint DEFAULT NULL COMMENT '单品模式关联的商品ID（item_type=1时非空，复用item-service）',
  `photo_url` mediumtext COLLATE utf8mb4_general_ci COMMENT 'Owned wardrobe photo URL or image data URI',
  `outfit_result_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT 'AI穿搭效果图URL（item_type=4时非空，来自ai_outfit_record.vton_result_url；v3.1新增）',
  `original_photo_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '用户原自拍照URL（item_type=4+model_image_source=photo时非空；用系统模特图时为NULL；v3.1新增）',
  `outfit_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci COMMENT 'AI搭配单品详情JSON：{items:[{itemId,itemName,shopId,shopName,category,price,imageUrl}],reason}（item_type=4时非空；v3.1新增）',
  `record_id` bigint DEFAULT NULL COMMENT '关联ai_outfit_record.id（item_type=4时非空，跨服务关联；v3.1新增）',
  `category` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '品类（中文：上衣/下装/鞋/帽子/包/配饰），item_type=3/4可空',
  `color` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '主色（中文：红色/黑色等），item_type=4为NULL',
  `style_tags` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '风格标签JSON数组，如 ["通勤","简约"]，item_type=4为NULL',
  `scene_desc` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '场景标注（item_type=3自拍照片用，如"周末出街"）',
  `is_active` tinyint NOT NULL DEFAULT '1' COMMENT '是否有效：1有效 0已删除',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_user_id` (`user_id`,`is_active`) USING BTREE,
  KEY `idx_user_item` (`user_id`,`item_id`) USING BTREE,
  KEY `idx_user_record` (`user_id`,`record_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='用户衣橱表（US-AT-16，v3.1 扩展 item_type=4）';

DELIMITER $$
CREATE TRIGGER IF NOT EXISTS mallwork_auth_account_version
BEFORE UPDATE ON `user` FOR EACH ROW
BEGIN
    IF NOT (NEW.status <=> OLD.status) OR NOT (NEW.role <=> OLD.role)
       OR NOT (BINARY NEW.password <=> BINARY OLD.password) THEN
        SET NEW.authority_version = GREATEST(OLD.authority_version + 1, NEW.authority_version);
    ELSE
        SET NEW.authority_version = GREATEST(OLD.authority_version, NEW.authority_version);
    END IF;
END$$
DELIMITER ;
