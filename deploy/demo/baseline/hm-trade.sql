CREATE TABLE `checkout_attempt_fence` (
  `id` bigint NOT NULL,
  `user_id` bigint NOT NULL,
  `request_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `payload_hash` char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `attempt_xid` varchar(128) COLLATE utf8mb4_general_ci NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `updated_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_attempt_user_key` (`user_id`,`request_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `checkout_request` (
  `id` bigint NOT NULL,
  `user_id` bigint NOT NULL,
  `request_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `payload_hash` char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `order_id` bigint DEFAULT NULL,
  `global_xid` varchar(128) COLLATE utf8mb4_general_ci NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_checkout_user_key` (`user_id`,`request_key`),
  KEY `idx_checkout_order` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `connector_request_nonce` (
  `key_id` varchar(96) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `nonce` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `expires_at` datetime(6) NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`key_id`,`nonce`),
  KEY `idx_connector_nonce_expiry` (`expires_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `coupon` (
  `id` bigint NOT NULL COMMENT '优惠券id',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '优惠券名称',
  `type` int NOT NULL COMMENT '优惠方式：1-满减券 2-折扣券',
  `coupon_type` tinyint NOT NULL DEFAULT '1' COMMENT '券类别：1-普通券 2-秒杀券',
  `discount_value` int NOT NULL COMMENT '优惠值：满减时为减免金额(分)，折扣时为折扣率(如85=8.5折)',
  `threshold_amount` int NOT NULL DEFAULT '0' COMMENT '使用门槛金额(分)，0表示无门槛',
  `purchase_price` int NOT NULL DEFAULT '0' COMMENT '购买价格(分)，0表示免费领取',
  `scope_type` tinyint NOT NULL DEFAULT '1' COMMENT '适用范围：1-全部商品 2-部分商品',
  `valid_days` int DEFAULT NULL COMMENT '领取后有效天数，NULL表示永久有效，0表示当天有效',
  `total_count` int NOT NULL DEFAULT '0' COMMENT '发行总量',
  `received_count` int NOT NULL DEFAULT '0' COMMENT '已领取数量',
  `used_count` int NOT NULL DEFAULT '0' COMMENT '已使用数量',
  `per_user_limit` int NOT NULL DEFAULT '1' COMMENT '每人限领数量',
  `begin_time` datetime DEFAULT NULL COMMENT '有效期开始时间，领后N天模式时为NULL',
  `end_time` datetime DEFAULT NULL COMMENT '有效期结束时间，领后N天模式时为NULL',
  `status` int NOT NULL DEFAULT '1' COMMENT '状态：1-上架 0-下架',
  `creater` bigint DEFAULT NULL COMMENT '创建者（商家用户ID），用于商家数据隔离',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_status_time` (`status`,`begin_time`,`end_time`) USING BTREE,
  KEY `idx_coupon_type` (`coupon_type`) USING BTREE,
  KEY `idx_creater` (`creater`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='订单详情表';

CREATE TABLE `coupon_item` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `coupon_id` bigint NOT NULL COMMENT '优惠券ID',
  `item_id` bigint NOT NULL COMMENT '商品ID',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_coupon_id` (`coupon_id`) USING BTREE,
  KEY `idx_item_id` (`item_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='优惠券-商品关联表';

CREATE TABLE `inventory_global_decision` (
  `xid` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `terminal_state` varchar(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `proof_source` varchar(32) COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'seata-tc',
  `verified_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`xid`),
  CONSTRAINT `ck_inventory_global_terminal` CHECK ((`terminal_state` in (_utf8mb4'COMMITTED',_utf8mb4'ROLLED_BACK')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `inventory_recovery_task` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `order_id` bigint NOT NULL,
  `reason` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `operation_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `payload` json DEFAULT NULL,
  `global_xid` varchar(128) COLLATE utf8mb4_general_ci DEFAULT NULL,
  `status` varchar(24) COLLATE utf8mb4_general_ci NOT NULL,
  `attempts` int NOT NULL DEFAULT '0',
  `next_attempt_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `lease_token` varchar(36) COLLATE utf8mb4_general_ci DEFAULT NULL,
  `lease_until` datetime(6) DEFAULT NULL,
  `last_error_code` varchar(64) COLLATE utf8mb4_general_ci DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `updated_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_order_reason` (`order_id`,`reason`),
  KEY `idx_pending` (`status`,`next_attempt_at`,`id`),
  KEY `idx_lease` (`status`,`lease_until`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `inventory_return_authorization` (
  `order_id` bigint NOT NULL,
  `merchant_id` bigint NOT NULL,
  `global_xid` varchar(128) COLLATE utf8mb4_general_ci DEFAULT NULL,
  `approved_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`order_id`,`merchant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `inventory_return_receipt` (
  `receipt_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `merchant_id` bigint NOT NULL,
  `receipt_key` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `order_id` bigint NOT NULL,
  `payload_hash` char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `global_xid` varchar(128) COLLATE utf8mb4_general_ci DEFAULT NULL,
  `received_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`receipt_id`),
  UNIQUE KEY `uk_merchant_receipt` (`merchant_id`,`receipt_key`),
  KEY `idx_return_order` (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `inventory_return_receipt_line` (
  `line_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `receipt_id` char(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `order_detail_id` bigint NOT NULL,
  `order_line_ref` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `item_id` bigint NOT NULL,
  `sku_id` bigint NOT NULL,
  `quantity` int NOT NULL,
  PRIMARY KEY (`line_id`),
  UNIQUE KEY `uk_receipt_line` (`receipt_id`,`order_detail_id`),
  KEY `idx_returned_line` (`order_detail_id`),
  CONSTRAINT `fk_return_receipt` FOREIGN KEY (`receipt_id`) REFERENCES `inventory_return_receipt` (`receipt_id`),
  CONSTRAINT `ck_return_quantity` CHECK ((`quantity` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `legacy_stock_release` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `order_id` bigint NOT NULL,
  `order_detail_id` bigint NOT NULL,
  `item_id` bigint NOT NULL,
  `merchant_id` bigint DEFAULT NULL,
  `quantity` int NOT NULL,
  `package_id` bigint DEFAULT NULL,
  `released_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_legacy_release_detail` (`order_detail_id`),
  KEY `idx_legacy_release_item` (`item_id`,`released_at`),
  CONSTRAINT `ck_legacy_release_quantity` CHECK ((`quantity` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order` (
  `id` bigint NOT NULL COMMENT '订单id',
  `total_fee` int NOT NULL DEFAULT '0' COMMENT '总金额（优惠后，不含运费），单位为分',
  `post_fee` int NOT NULL DEFAULT '0' COMMENT '运费（单位：分，后台统计用，前台展示在order_logistics）',
  `payment_type` tinyint NOT NULL COMMENT '支付类型，1、支付宝，2、微信，3、扣减余额',
  `user_id` bigint NOT NULL COMMENT '用户id',
  `coupon_id` bigint DEFAULT NULL COMMENT '使用的优惠券ID，未使用为NULL',
  `discount_amount` int NOT NULL DEFAULT '0' COMMENT '优惠金额，单位为分',
  `order_type` tinyint NOT NULL DEFAULT '1' COMMENT '订单类型：1-商品订单 2-优惠券购买订单 3-秒杀商品订单',
  `status` tinyint DEFAULT NULL COMMENT '订单的状态，1、待付款 2、待发货 3、已到货 4、交易成功 5、已关闭 6、已评价 7、退货审核中',
  `create_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `pay_time` timestamp NULL DEFAULT NULL COMMENT '支付时间',
  `consign_time` timestamp NULL DEFAULT NULL COMMENT '发货时间',
  `end_time` timestamp NULL DEFAULT NULL COMMENT '交易完成时间',
  `close_time` timestamp NULL DEFAULT NULL COMMENT '交易关闭时间',
  `comment_time` timestamp NULL DEFAULT NULL COMMENT '评价时间',
  `update_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `user_deleted` tinyint NOT NULL DEFAULT '0' COMMENT '用户端是否删除（0=可见, 1=用户已删除，进回收站）',
  `inventory_mode` enum('LEGACY','SKU') COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'LEGACY',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `multi_key_status_time` (`status`,`create_time`) USING BTREE,
  KEY `idx_user_status_deleted` (`user_id`,`status`,`user_deleted`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT;

CREATE TABLE `order_detail` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '订单详情id ',
  `order_id` bigint NOT NULL COMMENT '订单id',
  `item_id` bigint NOT NULL COMMENT 'sku商品id',
  `sku_id` bigint DEFAULT NULL COMMENT 'SKU ID（多SKU商品的具体规格组合；NULL=兼容旧数据）',
  `num` int NOT NULL COMMENT '购买数量',
  `name` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '商品标题',
  `price` int NOT NULL COMMENT '售价,单位：分',
  `cost_price` int NOT NULL DEFAULT '0' COMMENT '成本价快照（下单时从item/sku表拷贝，单位：分，用于历史利润统计）',
  `image` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT '' COMMENT '商品图片',
  `merchant_id` bigint DEFAULT NULL COMMENT '商家用户ID快照（下单时从item.creater拷贝，商品物理删除后仍可按商家查询订单）',
  `create_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `key_order_id` (`order_id`) USING BTREE,
  KEY `idx_item_id` (`item_id`) USING BTREE,
  KEY `idx_merchant_id` (`merchant_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='订单详情表';

CREATE TABLE `order_dispute` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `package_id` bigint NOT NULL,
  `buyer_id` bigint NOT NULL,
  `kind` varchar(16) NOT NULL,
  `description` varchar(500) NOT NULL,
  `evidence` varchar(500) DEFAULT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'OPEN',
  `resolution` varchar(500) DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `resolved_at` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_dispute_package_kind` (`package_id`,`kind`),
  KEY `idx_dispute_status` (`status`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_dispute_step` (
  `dispute_id` bigint NOT NULL,
  `revision` int NOT NULL,
  `actor_id` bigint NOT NULL,
  `actor_type` varchar(16) NOT NULL,
  `action` varchar(24) NOT NULL,
  `phase` varchar(24) NOT NULL,
  `note` varchar(500) NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`dispute_id`,`revision`),
  KEY `idx_dispute_step_time` (`created_at`,`dispute_id`,`revision`),
  CONSTRAINT `fk_dispute_step_case` FOREIGN KEY (`dispute_id`) REFERENCES `order_dispute` (`id`),
  CONSTRAINT `chk_dispute_step_action` CHECK ((((`actor_type` = _utf8mb4'PLATFORM') and (`action` in (_utf8mb4'ACCEPT',_utf8mb4'ASK_BUYER',_utf8mb4'ASK_MERCHANT',_utf8mb4'UPHOLD',_utf8mb4'DISMISS',_utf8mb4'MEDIATE',_utf8mb4'CLOSE'))) or ((`actor_type` = _utf8mb4'BUYER') and (`action` = _utf8mb4'EVIDENCE')) or ((`actor_type` = _utf8mb4'MERCHANT') and (`action` = _utf8mb4'REPLY')))),
  CONSTRAINT `chk_dispute_step_phase` CHECK ((`phase` in (_utf8mb4'OPEN',_utf8mb4'REVIEW',_utf8mb4'WAIT_BUYER',_utf8mb4'WAIT_MERCHANT',_utf8mb4'DECIDED',_utf8mb4'CLOSED'))),
  CONSTRAINT `chk_dispute_step_revision` CHECK ((`revision` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_logistics` (
  `order_id` bigint NOT NULL COMMENT '订单id，与订单表一对一',
  `logistics_type` tinyint NOT NULL DEFAULT '1' COMMENT '物流类型：1=国内快递 2=国际快递 3=专线物流 4=海外仓',
  `logistics_number` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT '' COMMENT '物流单号',
  `logistics_company` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT '' COMMENT '物流公司名称',
  `logistics_company_code` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '物流公司编码（如 SF/DHL/FEDEX，便于API对接）',
  `tracking_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '物流追踪链接（国际物流常用URL追踪）',
  `ship_from_address_id` bigint DEFAULT NULL COMMENT '发货地址ID（关联 shop_address.id）',
  `ship_from_text` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '发货地文本（冗余，如"广东深圳"/"海外仓-洛杉矶"）',
  `destination_country` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci DEFAULT NULL COMMENT '目的国（跨境专用，国内为空）',
  `customs_value` int DEFAULT NULL COMMENT '报关价值（单位：分，跨境专用）',
  `weight` int DEFAULT NULL COMMENT '包裹重量（单位：克）',
  `shipping_fee` int NOT NULL DEFAULT '0' COMMENT '运费（单位：分，商家承担，计入成本）',
  `contact` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '收件人',
  `mobile` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '收件人手机号码',
  `province` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '省',
  `city` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '市',
  `town` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '区',
  `street` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '街道',
  `create_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`order_id`) USING BTREE,
  KEY `idx_ship_from` (`ship_from_address_id`) USING BTREE,
  KEY `idx_logistics_type` (`logistics_type`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT;

CREATE TABLE `order_package_event` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `package_id` bigint NOT NULL,
  `actor_id` bigint NOT NULL,
  `actor_type` varchar(16) NOT NULL,
  `action` varchar(32) NOT NULL,
  `detail` varchar(500) DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  KEY `idx_package_event` (`package_id`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_case` (
  `id` bigint NOT NULL,
  `order_id` bigint NOT NULL,
  `package_id` bigint NOT NULL,
  `buyer_id` bigint NOT NULL,
  `merchant_id` bigint NOT NULL,
  `request_key` varchar(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `reason` varchar(500) NOT NULL,
  `status` varchar(24) NOT NULL,
  `version` bigint NOT NULL DEFAULT '1',
  `carrier` varchar(100) DEFAULT NULL,
  `tracking_number` varchar(80) DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `updated_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_return_case_request` (`package_id`,`buyer_id`,`request_key`),
  KEY `idx_return_case_package` (`package_id`,`status`,`id`),
  CONSTRAINT `chk_return_case_status` CHECK ((`status` in (_utf8mb4'PENDING_APPROVAL',_utf8mb4'AWAITING_WAYBILL',_utf8mb4'AWAITING_RECEIPT',_utf8mb4'PARTIALLY_RECEIVED',_utf8mb4'COMPLETED',_utf8mb4'CANCELLED',_utf8mb4'REJECTED',_utf8mb4'NEEDS_REVIEW'))),
  CONSTRAINT `chk_return_case_version` CHECK ((`version` > 0)),
  CONSTRAINT `chk_return_case_waybill` CHECK ((((`carrier` is null) and (`tracking_number` is null)) or ((`carrier` is not null) and (`tracking_number` is not null))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_case_inventory` (
  `receipt_id` bigint NOT NULL,
  `state` varchar(16) NOT NULL,
  `inventory_receipt_id` char(36) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `reason_code` varchar(48) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`receipt_id`),
  UNIQUE KEY `uk_case_inventory_receipt` (`inventory_receipt_id`),
  KEY `idx_case_inventory_review` (`state`,`receipt_id`),
  CONSTRAINT `fk_case_inventory_financial_receipt` FOREIGN KEY (`receipt_id`) REFERENCES `order_return_case_receipt` (`id`),
  CONSTRAINT `fk_case_inventory_stock_receipt` FOREIGN KEY (`inventory_receipt_id`) REFERENCES `inventory_return_receipt` (`receipt_id`),
  CONSTRAINT `chk_case_inventory_state` CHECK ((((`state` = _utf8mb4'QUEUED') and (`inventory_receipt_id` is not null) and (`reason_code` is null)) or ((`state` = _utf8mb4'NEEDS_REVIEW') and (`inventory_receipt_id` is null) and (`reason_code` is not null))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_case_inventory_audit` (
  `receipt_id` bigint NOT NULL,
  `action` varchar(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `actor_id` bigint NOT NULL,
  `note` varchar(500) NOT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`receipt_id`,`action`),
  CONSTRAINT `fk_case_inventory_audit_receipt` FOREIGN KEY (`receipt_id`) REFERENCES `order_return_case_inventory` (`receipt_id`),
  CONSTRAINT `chk_case_inventory_audit_action` CHECK ((`action` in (_utf8mb4'EXPLANATION',_utf8mb4'NO_RESTOCK'))),
  CONSTRAINT `chk_case_inventory_audit_actor` CHECK ((`actor_id` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_case_line` (
  `case_id` bigint NOT NULL,
  `order_detail_id` bigint NOT NULL,
  `requested_quantity` int NOT NULL,
  `received_quantity` int NOT NULL DEFAULT '0',
  PRIMARY KEY (`case_id`,`order_detail_id`),
  CONSTRAINT `fk_return_case_line` FOREIGN KEY (`case_id`) REFERENCES `order_return_case` (`id`),
  CONSTRAINT `chk_return_case_quantity` CHECK (((`requested_quantity` > 0) and (`received_quantity` >= 0) and (`received_quantity` <= `requested_quantity`)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_case_receipt` (
  `id` bigint NOT NULL,
  `order_id` bigint NOT NULL,
  `package_id` bigint NOT NULL,
  `case_id` bigint NOT NULL,
  `merchant_id` bigint NOT NULL,
  `request_key` varchar(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `case_version` bigint NOT NULL,
  `payment_ledger_id` bigint NOT NULL,
  `goods_minor` bigint NOT NULL,
  `freight_minor` bigint NOT NULL,
  `state` varchar(12) NOT NULL,
  `global_xid` varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `settled_at` datetime(6) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_return_receipt_request` (`case_id`,`request_key`),
  KEY `idx_return_receipt_package` (`package_id`,`state`),
  CONSTRAINT `fk_return_receipt_case` FOREIGN KEY (`case_id`) REFERENCES `order_return_case` (`id`),
  CONSTRAINT `chk_return_receipt_amount` CHECK (((`goods_minor` >= 0) and (`freight_minor` >= 0) and (`payment_ledger_id` > 0))),
  CONSTRAINT `chk_return_receipt_state` CHECK ((((`state` = _utf8mb4'PENDING') and (`settled_at` is null)) or ((`state` = _utf8mb4'SETTLED') and (`global_xid` is not null) and (`settled_at` is not null))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_case_receipt_line` (
  `receipt_id` bigint NOT NULL,
  `order_detail_id` bigint NOT NULL,
  `received_quantity` int NOT NULL,
  PRIMARY KEY (`receipt_id`,`order_detail_id`),
  CONSTRAINT `fk_return_receipt_line` FOREIGN KEY (`receipt_id`) REFERENCES `order_return_case_receipt` (`id`),
  CONSTRAINT `chk_return_receipt_quantity` CHECK ((`received_quantity` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_case_resolution` (
  `case_id` bigint NOT NULL,
  `case_version` bigint NOT NULL,
  `actor_id` bigint NOT NULL,
  `decision` varchar(16) NOT NULL,
  `note` varchar(500) NOT NULL,
  `payment_ledger_id` bigint DEFAULT NULL,
  `resolved_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`case_id`),
  CONSTRAINT `fk_return_resolution_case` FOREIGN KEY (`case_id`) REFERENCES `order_return_case` (`id`),
  CONSTRAINT `chk_return_resolution_decision` CHECK ((((`decision` = _utf8mb4'RESUME') and (`payment_ledger_id` is not null) and (`payment_ledger_id` > 0)) or ((`decision` = _utf8mb4'CLOSE') and (`payment_ledger_id` is null))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_freight` (
  `case_id` bigint NOT NULL,
  `waybill_hash` char(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `amount_minor` int NOT NULL,
  `state` varchar(20) NOT NULL,
  `confirmed_by` bigint DEFAULT NULL,
  `confirmed_at` datetime(6) DEFAULT NULL,
  `settled_at` datetime(6) DEFAULT NULL,
  `updated_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`case_id`),
  KEY `idx_freight_pending` (`state`,`updated_at`,`case_id`),
  CONSTRAINT `fk_freight_case` FOREIGN KEY (`case_id`) REFERENCES `order_return_case` (`id`),
  CONSTRAINT `ck_freight_amount` CHECK ((`amount_minor` > 0)),
  CONSTRAINT `ck_freight_state` CHECK ((`state` in (_utf8mb4'REQUESTED',_utf8mb4'DECLINED',_utf8mb4'APPROVED',_utf8mb4'INSUFFICIENT',_utf8mb4'PAID')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_payment_basis` (
  `order_id` bigint NOT NULL,
  `checkout_coupon_id` bigint DEFAULT NULL,
  `checkout_goods_minor` int NOT NULL,
  `checkout_discount_minor` int NOT NULL,
  `charged_freight_minor` int NOT NULL,
  `allocation_status` varchar(16) NOT NULL,
  `captured_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`order_id`),
  CONSTRAINT `chk_return_basis_money` CHECK (((`checkout_goods_minor` >= 0) and (`charged_freight_minor` >= 0))),
  CONSTRAINT `chk_return_basis_status` CHECK ((`allocation_status` in (_utf8mb4'MATCHED',_utf8mb4'MANUAL_REVIEW')))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_return_payment_line` (
  `order_detail_id` bigint NOT NULL,
  `order_id` bigint NOT NULL,
  `merchant_id` bigint NOT NULL,
  `purchased_quantity` int NOT NULL,
  `gross_minor` bigint NOT NULL,
  `coupon_applies` tinyint(1) NOT NULL,
  `goods_paid_minor` bigint DEFAULT NULL,
  PRIMARY KEY (`order_detail_id`),
  KEY `idx_return_line_order_merchant` (`order_id`,`merchant_id`,`order_detail_id`),
  CONSTRAINT `chk_return_line_evidence` CHECK (((`purchased_quantity` > 0) and (`gross_minor` >= 0) and ((`goods_paid_minor` is null) or ((`goods_paid_minor` >= 0) and (`goods_paid_minor` <= `gross_minor`)))))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `order_store_package` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `order_id` bigint NOT NULL,
  `merchant_id` bigint NOT NULL,
  `status` int NOT NULL,
  `paid_amount` bigint NOT NULL,
  `refunded_amount` bigint NOT NULL DEFAULT '0',
  `logistics_company` varchar(100) DEFAULT NULL,
  `logistics_number` varchar(100) DEFAULT NULL,
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_order_store` (`order_id`,`merchant_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `recommendation_business_outbox` (
  `fact_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `payload` mediumtext COLLATE utf8mb4_general_ci NOT NULL,
  `state` varchar(16) COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PENDING',
  `created_at` timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`fact_key`),
  KEY `business_due` (`state`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `sales_daily_aggregate` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `merchant_id` bigint NOT NULL,
  `item_id` bigint NOT NULL,
  `sku_id` bigint NOT NULL,
  `sales_day` date NOT NULL,
  `paid_quantity` bigint NOT NULL DEFAULT '0',
  `reversed_quantity` bigint NOT NULL DEFAULT '0',
  `revision` bigint NOT NULL DEFAULT '1',
  `updated_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sales_daily_sku` (`merchant_id`,`sku_id`,`sales_day`),
  KEY `idx_sales_daily_page` (`merchant_id`,`sales_day`,`id`),
  CONSTRAINT `ck_sales_daily_quantities` CHECK (((`paid_quantity` >= 0) and (`reversed_quantity` >= 0) and (`reversed_quantity` <= `paid_quantity`)))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `sales_line_fact` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `order_id` bigint NOT NULL,
  `order_detail_id` bigint NOT NULL,
  `source_fact_ref` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `merchant_id` bigint NOT NULL,
  `item_id` bigint NOT NULL,
  `sku_id` bigint NOT NULL,
  `paid_quantity` int NOT NULL,
  `paid_at` datetime(6) NOT NULL,
  `global_xid` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sales_order_line` (`order_detail_id`),
  UNIQUE KEY `uk_sales_source_fact` (`source_fact_ref`),
  KEY `idx_sales_merchant_day` (`merchant_id`,`paid_at`,`id`),
  KEY `idx_sales_sku_day` (`merchant_id`,`sku_id`,`paid_at`),
  CONSTRAINT `ck_sales_paid_quantity` CHECK ((`paid_quantity` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `sales_reversal_fact` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `source_fact_ref` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `order_detail_id` bigint NOT NULL,
  `merchant_id` bigint NOT NULL,
  `item_id` bigint NOT NULL,
  `sku_id` bigint NOT NULL,
  `quantity` int NOT NULL,
  `source_type` varchar(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `source_ref` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `occurred_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  `global_xid` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_sales_reversal_source` (`source_fact_ref`),
  KEY `idx_sales_reversal_line` (`order_detail_id`),
  KEY `idx_sales_reversal_sku` (`merchant_id`,`sku_id`,`occurred_at`),
  CONSTRAINT `ck_sales_reversal_quantity` CHECK ((`quantity` > 0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE `seckill_coupon` (
  `coupon_id` bigint NOT NULL COMMENT '优惠券ID，关联coupon.id，与优惠券表一对一',
  `seckill_stock` int NOT NULL COMMENT '秒杀库存数量，独立于优惠券总发行量',
  `rush_begin_time` datetime NOT NULL COMMENT '开抢时间',
  `rush_end_time` datetime NOT NULL COMMENT '抢购结束时间',
  `max_per_user` int NOT NULL DEFAULT '1' COMMENT '每人限领数量',
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `sold_stock` int DEFAULT '0' COMMENT '已售库存',
  PRIMARY KEY (`coupon_id`) USING BTREE,
  KEY `idx_rush_time` (`rush_begin_time`,`rush_end_time`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='秒杀优惠券预热表，与优惠券表一对一关联';

CREATE TABLE `seckill_item` (
  `item_id` bigint NOT NULL COMMENT '商品ID，关联hm-item.item.id，与商品表一对一',
  `seckill_stock` int NOT NULL COMMENT '秒杀库存数量，独立于商品普通库存',
  `seckill_price` int NOT NULL COMMENT '秒杀价格，单位：分',
  `max_per_user` int NOT NULL DEFAULT '1' COMMENT '每人限购数量',
  `rush_begin_time` timestamp NOT NULL COMMENT '开抢时间',
  `rush_end_time` timestamp NOT NULL COMMENT '抢购结束时间',
  `create_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `sold_stock` int DEFAULT '0' COMMENT '已售库存',
  PRIMARY KEY (`item_id`) USING BTREE,
  KEY `idx_rush_time` (`rush_begin_time`,`rush_end_time`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='秒杀商品预热表，与商品表一对一关联';

CREATE TABLE `sku_order_inventory` (
  `order_id` bigint NOT NULL,
  `deduct_payload` json NOT NULL,
  `global_xid` varchar(128) COLLATE utf8mb4_general_ci DEFAULT NULL,
  `created_at` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (`order_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci;

CREATE TABLE `undo_log` (
  `branch_id` bigint NOT NULL COMMENT 'branch transaction id',
  `xid` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'global transaction id',
  `context` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'undo_log context,such as serialization',
  `rollback_info` longblob NOT NULL COMMENT 'rollback info',
  `log_status` int NOT NULL COMMENT '0:normal status,1:defense status',
  `log_created` datetime(6) NOT NULL COMMENT 'create datetime',
  `log_modified` datetime(6) NOT NULL COMMENT 'modify datetime',
  UNIQUE KEY `ux_undo_log` (`xid`,`branch_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci ROW_FORMAT=DYNAMIC COMMENT='AT transaction mode undo table';

CREATE TABLE `user_coupon` (
  `id` bigint NOT NULL COMMENT '主键，雪花算法生成',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `coupon_id` bigint NOT NULL COMMENT '优惠券ID',
  `status` tinyint NOT NULL DEFAULT '1' COMMENT '状态：1-未使用 2-已下单 3-已支付 4-已过期',
  `order_id` bigint DEFAULT NULL COMMENT '使用时的订单ID',
  `receive_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '领取时间',
  `expire_time` datetime DEFAULT NULL COMMENT '过期时间，NULL表示永久有效',
  `use_time` datetime DEFAULT NULL COMMENT '使用时间',
  `create_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE KEY `uk_user_coupon` (`user_id`,`coupon_id`) USING BTREE COMMENT '同一用户同一优惠券只能领一张',
  KEY `idx_coupon_id` (`coupon_id`) USING BTREE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci ROW_FORMAT=COMPACT COMMENT='用户优惠券关联表';
