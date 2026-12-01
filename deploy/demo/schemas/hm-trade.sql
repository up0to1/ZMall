CREATE DATABASE IF NOT EXISTS `hm-trade` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE `hm-trade`;
CREATE TABLE IF NOT EXISTS `coupon`  (
  `id` bigint NOT NULL COMMENT '优惠券id',
  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '优惠券名称',
  `type` int NOT NULL COMMENT '优惠方式：1-满减券 2-折扣券',
  `coupon_type` tinyint NOT NULL DEFAULT 1 COMMENT '券类别：1-普通券 2-秒杀券',
  `discount_value` int NOT NULL COMMENT '优惠值：满减时为减免金额(分)，折扣时为折扣率(如85=8.5折)',
  `threshold_amount` int NOT NULL DEFAULT 0 COMMENT '使用门槛金额(分)，0表示无门槛',
  `purchase_price` int NOT NULL DEFAULT 0 COMMENT '购买价格(分)，0表示免费领取',
  `scope_type` tinyint NOT NULL DEFAULT 1 COMMENT '适用范围：1-全部商品 2-部分商品',
  `valid_days` int NULL DEFAULT NULL COMMENT '领取后有效天数，NULL表示永久有效，0表示当天有效',
  `total_count` int NOT NULL DEFAULT 0 COMMENT '发行总量',
  `received_count` int NOT NULL DEFAULT 0 COMMENT '已领取数量',
  `used_count` int NOT NULL DEFAULT 0 COMMENT '已使用数量',
  `per_user_limit` int NOT NULL DEFAULT 1 COMMENT '每人限领数量',
  `begin_time` datetime(0) NULL DEFAULT NULL COMMENT '有效期开始时间，领后N天模式时为NULL',
  `end_time` datetime(0) NULL DEFAULT NULL COMMENT '有效期结束时间，领后N天模式时为NULL',
  `status` int NOT NULL DEFAULT 1 COMMENT '状态：1-上架 0-下架',
  `creater` bigint NULL DEFAULT NULL COMMENT '创建者（商家用户ID），用于商家数据隔离',
  `create_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_status_time`(`status`, `begin_time`, `end_time`) USING BTREE,
  INDEX `idx_coupon_type`(`coupon_type`) USING BTREE,
  INDEX `idx_creater`(`creater`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '订单详情表' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `coupon_item`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键',
  `coupon_id` bigint NOT NULL COMMENT '优惠券ID',
  `item_id` bigint NOT NULL COMMENT '商品ID',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_coupon_id`(`coupon_id`) USING BTREE,
  INDEX `idx_item_id`(`item_id`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '优惠券-商品关联表' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `order`  (
  `id` bigint NOT NULL COMMENT '订单id',
  `total_fee` int NOT NULL DEFAULT 0 COMMENT '总金额（优惠后，不含运费），单位为分',
  `post_fee` int NOT NULL DEFAULT 0 COMMENT '运费（单位：分，后台统计用，前台展示在order_logistics）',
  `payment_type` tinyint NOT NULL COMMENT '支付类型，1、支付宝，2、微信，3、扣减余额',
  `user_id` bigint NOT NULL COMMENT '用户id',
  `coupon_id` bigint NULL DEFAULT NULL COMMENT '使用的优惠券ID，未使用为NULL',
  `discount_amount` int NOT NULL DEFAULT 0 COMMENT '优惠金额，单位为分',
  `order_type` tinyint NOT NULL DEFAULT 1 COMMENT '订单类型：1-商品订单 2-优惠券购买订单 3-秒杀商品订单',
  `status` tinyint NULL DEFAULT NULL COMMENT '订单的状态，1、待付款 2、待发货 3、已到货 4、交易成功 5、已关闭 6、已评价 7、退货审核中',
  `create_time` timestamp(0) NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `pay_time` timestamp(0) NULL DEFAULT NULL COMMENT '支付时间',
  `consign_time` timestamp(0) NULL DEFAULT NULL COMMENT '发货时间',
  `end_time` timestamp(0) NULL DEFAULT NULL COMMENT '交易完成时间',
  `close_time` timestamp(0) NULL DEFAULT NULL COMMENT '交易关闭时间',
  `comment_time` timestamp(0) NULL DEFAULT NULL COMMENT '评价时间',
  `update_time` timestamp(0) NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  `user_deleted` tinyint NOT NULL DEFAULT 0 COMMENT '用户端是否删除（0=可见, 1=用户已删除，进回收站）',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `multi_key_status_time`(`status`, `create_time`) USING BTREE,
  INDEX `idx_user_status_deleted`(`user_id`, `status`, `user_deleted`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `order_detail`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '订单详情id ',
  `order_id` bigint NOT NULL COMMENT '订单id',
  `item_id` bigint NOT NULL COMMENT 'sku商品id',
  `sku_id` bigint NULL DEFAULT NULL COMMENT 'SKU ID（多SKU商品的具体规格组合；NULL=兼容旧数据）',
  `num` int NOT NULL COMMENT '购买数量',
  `name` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '商品标题',
  `price` int NOT NULL COMMENT '售价,单位：分',
  `cost_price` int NOT NULL DEFAULT 0 COMMENT '成本价快照（下单时从item/sku表拷贝，单位：分，用于历史利润统计）',
  `image` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT '' COMMENT '商品图片',
  `merchant_id` bigint NULL DEFAULT NULL COMMENT '商家用户ID快照（下单时从item.creater拷贝，商品物理删除后仍可按商家查询订单）',
  `create_time` timestamp(0) NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp(0) NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `key_order_id`(`order_id`) USING BTREE,
  INDEX `idx_item_id`(`item_id`) USING BTREE,
  INDEX `idx_merchant_id`(`merchant_id`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '订单详情表' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `order_logistics`  (
  `order_id` bigint NOT NULL COMMENT '订单id，与订单表一对一',
  `logistics_type` tinyint NOT NULL DEFAULT 1 COMMENT '物流类型：1=国内快递 2=国际快递 3=专线物流 4=海外仓',
  `logistics_number` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT '' COMMENT '物流单号',
  `logistics_company` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT '' COMMENT '物流公司名称',
  `logistics_company_code` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '物流公司编码（如 SF/DHL/FEDEX，便于API对接）',
  `tracking_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '物流追踪链接（国际物流常用URL追踪）',
  `ship_from_address_id` bigint NULL DEFAULT NULL COMMENT '发货地址ID（关联 shop_address.id）',
  `ship_from_text` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '发货地文本（冗余，如\"广东深圳\"/\"海外仓-洛杉矶\"）',
  `destination_country` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '目的国（跨境专用，国内为空）',
  `customs_value` int NULL DEFAULT NULL COMMENT '报关价值（单位：分，跨境专用）',
  `weight` int NULL DEFAULT NULL COMMENT '包裹重量（单位：克）',
  `shipping_fee` int NOT NULL DEFAULT 0 COMMENT '运费（单位：分，商家承担，计入成本）',
  `contact` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '收件人',
  `mobile` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '收件人手机号码',
  `province` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '省',
  `city` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '市',
  `town` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '区',
  `street` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '街道',
  `create_time` timestamp(0) NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp(0) NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`order_id`) USING BTREE,
  INDEX `idx_ship_from`(`ship_from_address_id`) USING BTREE,
  INDEX `idx_logistics_type`(`logistics_type`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `seckill_coupon`  (
  `coupon_id` bigint NOT NULL COMMENT '优惠券ID，关联coupon.id，与优惠券表一对一',
  `seckill_stock` int NOT NULL COMMENT '秒杀库存数量，独立于优惠券总发行量',
  `rush_begin_time` datetime(0) NOT NULL COMMENT '开抢时间',
  `rush_end_time` datetime(0) NOT NULL COMMENT '抢购结束时间',
  `max_per_user` int NOT NULL DEFAULT 1 COMMENT '每人限领数量',
  `create_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  `sold_stock` int NULL DEFAULT 0 COMMENT '已售库存',
  PRIMARY KEY (`coupon_id`) USING BTREE,
  INDEX `idx_rush_time`(`rush_begin_time`, `rush_end_time`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '秒杀优惠券预热表，与优惠券表一对一关联' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `seckill_item`  (
  `item_id` bigint NOT NULL COMMENT '商品ID，关联hm-item.item.id，与商品表一对一',
  `seckill_stock` int NOT NULL COMMENT '秒杀库存数量，独立于商品普通库存',
  `seckill_price` int NOT NULL COMMENT '秒杀价格，单位：分',
  `max_per_user` int NOT NULL DEFAULT 1 COMMENT '每人限购数量',
  `rush_begin_time` timestamp(0) NOT NULL COMMENT '开抢时间',
  `rush_end_time` timestamp(0) NOT NULL COMMENT '抢购结束时间',
  `create_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  `sold_stock` int NULL DEFAULT 0 COMMENT '已售库存',
  PRIMARY KEY (`item_id`) USING BTREE,
  INDEX `idx_rush_time`(`rush_begin_time`, `rush_end_time`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '秒杀商品预热表，与商品表一对一关联' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `undo_log`  (
  `branch_id` bigint NOT NULL COMMENT 'branch transaction id',
  `xid` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'global transaction id',
  `context` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT 'undo_log context,such as serialization',
  `rollback_info` longblob NOT NULL COMMENT 'rollback info',
  `log_status` int NOT NULL COMMENT '0:normal status,1:defense status',
  `log_created` datetime(6) NOT NULL COMMENT 'create datetime',
  `log_modified` datetime(6) NOT NULL COMMENT 'modify datetime',
  UNIQUE INDEX `ux_undo_log`(`xid`, `branch_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'AT transaction mode undo table' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `user_coupon`  (
  `id` bigint NOT NULL COMMENT '主键，雪花算法生成',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `coupon_id` bigint NOT NULL COMMENT '优惠券ID',
  `status` tinyint NOT NULL DEFAULT 1 COMMENT '状态：1-未使用 2-已下单 3-已支付 4-已过期',
  `order_id` bigint NULL DEFAULT NULL COMMENT '使用时的订单ID',
  `receive_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '领取时间',
  `expire_time` datetime(0) NULL DEFAULT NULL COMMENT '过期时间，NULL表示永久有效',
  `use_time` datetime(0) NULL DEFAULT NULL COMMENT '使用时间',
  `create_time` timestamp(0) NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` timestamp(0) NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user_coupon`(`user_id`, `coupon_id`) USING BTREE COMMENT '同一用户同一优惠券只能领一张',
  INDEX `idx_coupon_id`(`coupon_id`) USING BTREE
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户优惠券关联表' ROW_FORMAT = Compact;
