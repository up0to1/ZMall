CREATE DATABASE IF NOT EXISTS `hm-user` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE `hm-user`;
CREATE TABLE IF NOT EXISTS `address`  (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `user_id` bigint NULL DEFAULT NULL COMMENT '用户ID',
  `province` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '省',
  `city` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '市',
  `town` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '县/区',
  `mobile` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '手机',
  `street` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '详细地址',
  `contact` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '联系人',
  `is_default` tinyint NULL DEFAULT 0 COMMENT '是否是默认 1默认 0否',
  `notes` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '备注',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `user_id`(`user_id`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `ai_credits_account`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `free_credits` int NOT NULL DEFAULT 0 COMMENT '赠送 credits 当前余额（与 Redis ai:credits:free:{userId} Hash value 之和一致）',
  `paid_credits` int NOT NULL DEFAULT 0 COMMENT '充值 credits 当前余额（永久有效，与 Redis ai:credits:paid:{userId} 一致）',
  `total_gifted` int NOT NULL DEFAULT 0 COMMENT '累计赠送 credits（含已过期已消耗）',
  `total_recharged` int NOT NULL DEFAULT 0 COMMENT '累计充值 credits',
  `total_consumed` int NOT NULL DEFAULT 0 COMMENT '累计确认消耗 credits（confirm 后累加）',
  `total_rolled_back` int NOT NULL DEFAULT 0 COMMENT '累计回滚 credits（rollback 后累加）',
  `total_awarded` int NOT NULL DEFAULT 0 COMMENT '累计激励奖励 credits',
  `first_gift_received` tinyint NOT NULL DEFAULT 0 COMMENT '是否已领取首次赠送：1=是 0=否（用于前端弹窗提示）',
  `status` tinyint NOT NULL DEFAULT 1 COMMENT '状态：1=正常 2=冻结',
  `create_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user_id`(`user_id`) USING BTREE,
  INDEX `idx_status`(`status`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'AI Credits 账户表（v3 积分制）' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `ai_credits_recharge`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `amount_fen` int NOT NULL COMMENT '充值金额（分），1 元 = 100 分',
  `credits` int NOT NULL COMMENT '充值 credits 数',
  `pay_order_no` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '支付订单号（幂等校验用，唯一索引）',
  `package_id` tinyint NULL DEFAULT NULL COMMENT '套餐标识：1=10元50credits / 2=20元110credits / 3=50元300credits / 4=100元650credits',
  `status` tinyint NOT NULL DEFAULT 1 COMMENT '状态：1=成功 2=失败',
  `create_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_pay_order_no`(`pay_order_no`) USING BTREE,
  INDEX `idx_user_id`(`user_id`, `status`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'AI Credits 充值记录表（v3 积分制）' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `user`  (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `username` varchar(50) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '用户名',
  `password` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '密码，加密存储',
  `phone` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '注册手机号',
  `create_time` datetime(0) NOT NULL COMMENT '创建时间',
  `update_time` datetime(0) NOT NULL,
  `status` int NULL DEFAULT 1 COMMENT '使用状态（1正常 2冻结）',
  `balance` int NULL DEFAULT 0 COMMENT '账户余额，单位：分',
  `role` int NOT NULL DEFAULT 1 COMMENT '用户角色：1-普通用户 2-商家管理员 3-平台管理员（受控运维授予）',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `username`(`username`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户表' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `user_body_profile`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `profile_name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '档案名称（如\"2026年7月身材\"）',
  `gender` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '性别：male/female',
  `height` int NULL DEFAULT NULL COMMENT '身高(cm) 140-210',
  `weight` decimal(5, 1) NULL DEFAULT NULL COMMENT '体重(kg) 35-150',
  `shoulder_width` decimal(5, 1) NULL DEFAULT NULL COMMENT '肩宽(cm) 35-55',
  `bust` decimal(5, 1) NULL DEFAULT NULL COMMENT '胸围(cm) 70-130',
  `waist` decimal(5, 1) NULL DEFAULT NULL COMMENT '腰围(cm) 50-130',
  `hip` decimal(5, 1) NULL DEFAULT NULL COMMENT '臀围(cm) 70-140',
  `foot_length` decimal(4, 1) NULL DEFAULT NULL COMMENT '脚长(cm) 20-32',
  `foot_width` decimal(4, 1) NULL DEFAULT NULL COMMENT '脚宽(cm) 8-12',
  `head_circumference` decimal(5, 1) NULL DEFAULT NULL COMMENT '头围(cm) 50-65',
  `age_range` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '年龄段：18-25/26-35/36-45/46+',
  `body_type` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '体型：slim/standard/curvy/plus',
  `is_default` tinyint NOT NULL DEFAULT 0 COMMENT '是否默认档案：1=默认 0=普通',
  `is_active` tinyint NOT NULL DEFAULT 1 COMMENT '是否有效：1有效 0已删除',
  `measured_at` date NULL DEFAULT NULL COMMENT '测量日期',
  `create_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user_id_active`(`user_id`, `is_active`) USING BTREE,
  INDEX `idx_user_default`(`user_id`, `is_default`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户身体信息档案（AI 随心搭尺码推荐用）' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `user_browse_history`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `item_id` bigint NOT NULL COMMENT '商品ID（关联 item.id）',
  `shop_id` bigint NULL DEFAULT NULL COMMENT '店铺ID（冗余，便于按店铺聚合）',
  `category` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '商品品类（冗余，上衣/下装/鞋等）',
  `view_duration` int NULL DEFAULT 0 COMMENT '停留时长（秒），前端上报，<5s 视为误点击',
  `view_source` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '浏览来源：search（搜索）/ recommend（推荐）/ ai_outfit（AI 搭配）/ shop（店铺页）/ direct（直接访问）',
  `view_count` int NOT NULL DEFAULT 1 COMMENT '累计浏览次数（同一商品多次访问时累加）',
  `last_viewed_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最后浏览时间',
  `created_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '首次浏览时间',
  `updated_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user_item`(`user_id`, `item_id`) USING BTREE,
  INDEX `idx_user_last`(`user_id`, `last_viewed_at`) USING BTREE,
  INDEX `idx_user_shop`(`user_id`, `shop_id`) USING BTREE,
  INDEX `idx_last_viewed`(`last_viewed_at`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户浏览记录（AI 随心搭 Phase 2.5 个性化推荐数据源，2026-07-28 新增）' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `user_favorite`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `item_id` bigint NOT NULL COMMENT '商品ID（关联 item.id）',
  `create_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '收藏时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user_item`(`user_id`, `item_id`) USING BTREE,
  INDEX `idx_user_id`(`user_id`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户商品收藏表' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `user_preference`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `preference_json` json NULL COMMENT '偏好 JSON（如 {\"dislikeColors\":[\"red\"],\"wantStyleTags\":[\"通勤\"],\"priceRange\":[200,800]}）',
  `last_updated_at` datetime(0) NULL DEFAULT NULL COMMENT '最近一次偏好更新时间',
  `create_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  UNIQUE INDEX `uk_user_id`(`user_id`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户偏好持久化表（Phase 2.5）' ROW_FORMAT = Compact;

CREATE TABLE IF NOT EXISTS `user_wardrobe`  (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '衣橱条目ID',
  `user_id` bigint NOT NULL COMMENT '用户ID',
  `item_type` tinyint NOT NULL COMMENT '条目类型：1=单品模式(关联商品) 2=自定义上传(无商品关联) 3=全身穿搭自拍照片 4=AI搭配效果图(accept自动入库)',
  `item_id` bigint NULL DEFAULT NULL COMMENT '单品模式关联的商品ID（item_type=1时非空，复用item-service）',
  `photo_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '自定义上传的衣物图或全身自拍照片OSS URL（item_type=2/3时非空）',
  `outfit_result_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'AI穿搭效果图URL（item_type=4时非空，来自ai_outfit_record.vton_result_url；v3.1新增）',
  `original_photo_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '用户原自拍照URL（item_type=4+model_image_source=photo时非空；用系统模特图时为NULL；v3.1新增）',
  `outfit_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT 'AI搭配单品详情JSON：{items:[{itemId,itemName,shopId,shopName,category,price,imageUrl}],reason}（item_type=4时非空；v3.1新增）',
  `record_id` bigint NULL DEFAULT NULL COMMENT '关联ai_outfit_record.id（item_type=4时非空，跨服务关联；v3.1新增）',
  `category` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '品类（中文：上衣/下装/鞋/帽子/包/配饰），item_type=3/4可空',
  `color` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '主色（中文：红色/黑色等），item_type=4为NULL',
  `style_tags` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '风格标签JSON数组，如 [\"通勤\",\"简约\"]，item_type=4为NULL',
  `scene_desc` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '场景标注（item_type=3自拍照片用，如\"周末出街\"）',
  `is_active` tinyint NOT NULL DEFAULT 1 COMMENT '是否有效：1有效 0已删除',
  `create_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  INDEX `idx_user_id`(`user_id`, `is_active`) USING BTREE,
  INDEX `idx_user_item`(`user_id`, `item_id`) USING BTREE,
  INDEX `idx_user_record`(`user_id`, `record_id`) USING BTREE
) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '用户衣橱表（US-AT-16，v3.1 扩展 item_type=4）' ROW_FORMAT = Compact;
