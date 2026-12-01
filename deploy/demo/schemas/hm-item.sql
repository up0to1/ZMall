CREATE DATABASE IF NOT EXISTS `hm-item` CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE `hm-item`;
CREATE TABLE IF NOT EXISTS `ai_model_image_feedback`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',

  `task_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '关联的 AI 任务ID',

  `user_id` bigint NOT NULL COMMENT '提交反馈的商家userId',

  `shop_id` bigint NULL DEFAULT NULL COMMENT '店铺ID（等于商家userId）',

  `feedback_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '反馈类型: RATING(评分)/REJECT(拒绝)',

  `star_rating` tinyint NULL DEFAULT NULL COMMENT '五星评分（1-5，feedback_type=RATING 时必填）',

  `rating_tags` json NULL COMMENT '评分标签数组（如[\"质感好\",\"比例协调\"]）',

  `rating_note` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '评分备注',

  `reject_reason` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '拒绝原因（feedback_type=REJECT 时必填，≥20 字可奖励 credit）',

  `result_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '评分对应的最终效果图URL（入池时用）',

  `item_ids` json NULL COMMENT '任务对应的商品ID列表（入池时记录搭配商品）',

  `awarded_credits` int NOT NULL DEFAULT 0 COMMENT '本次反馈已奖励的 credits 数（0=未奖励）',

  `saved_to_pool` tinyint NOT NULL DEFAULT 0 COMMENT '是否已入系统模特图池（0=否, 1=是）',

  `created_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  PRIMARY KEY (`id`) USING BTREE,

  UNIQUE INDEX `uk_task_id_type`(`task_id`, `feedback_type`) USING BTREE COMMENT '同一任务同类型反馈仅允许一次',

  INDEX `idx_user_created`(`user_id`, `created_at`) USING BTREE COMMENT '查每日奖励次数用'

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'AI模特任务反馈（评分与拒绝原因）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `ai_outfit_record`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',

  `task_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '关联 ai_task.task_id（阶段二 VTON 任务ID）',

  `user_id` bigint NOT NULL COMMENT '用户ID',

  `round` int NULL DEFAULT 1 COMMENT '第几轮推荐（同一会话内多轮反馈时递增）',

  `outfit_index` int NOT NULL COMMENT 'Top3 中的索引 0/1/2',

  `outfit_json` json NOT NULL COMMENT '套装详情 JSON（v3.2 完整结构）：{items: [{itemId, itemName, shopId, shopName, category, price, imageUrl, color, size, isMain, isWardrobePicked, stockStatus}], reason, score, sizeMap, context: {targetGender, photoMode, styleTags, sceneDesc, color, categories, shopIds, budgetMax, season, round, modelProfile}, feedbackHistory: [{round, action, reason}], vtonMeta: {modelImageSource, modelImageId, userPhotoUrl, creditsConsumed}}',

  `vton_result_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT 'VTON 最终效果图 URL',

  `user_photo_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '用户原自拍照 OSS URL（accept 时持久化；model_image_source=photo 时非空，system_pool/ai_generated 时为 NULL；v3.1 新增）',

  `model_image_source` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '模特图来源: photo（用户照片）/ system_pool（系统模特图）/ ai_generated（AI生成）',

  `model_image_id` bigint NULL DEFAULT NULL COMMENT 'system_model_image.id（model_image_source=system_pool/ai_generated 时）',
  `system_model_image_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '系统默认模特图 URL（用户选定系统模特时非空；真人照片模式为 NULL；2026-08-06 新增）',
  `order_id` bigint NULL DEFAULT NULL COMMENT '关联订单ID（已下单状态时非空；订单取消/超时后清空，2026-08-06 新增）',
  `prev_accepted` tinyint NULL DEFAULT NULL COMMENT '下单前 accepted 快照（订单取消/超时回退用，2026-08-06 新增）',
  `prev_accepted_action` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '下单前 accepted_action 快照（订单取消/超时回退用，2026-08-06 新增）',


  `accepted` tinyint NULL DEFAULT 1 COMMENT '用户操作状态（v3.2 修订）：1=满意（加购/下单/保存到衣橱） 0=不满意（反馈调整/换一套） 2=未操作（24h 定时任务标记）',

  `accepted_action` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '满意动作: cart（加购）/ order（下单）/ saved（保存到衣橱，v3.2 新增）',

  `accepted_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '操作类型细分（v3.2 新增）：replace_single / uncoordinated / item_dislike / regenerate / style_mismatch / random / closed',

  `feedback_summary` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '反馈摘要（accepted=0 时记录，用于画像负样本；v3.2 新增）',

  `context_json` text CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL COMMENT '搭配上下文 JSON（性别/风格/场景/模特档案等，便于离线分析；v3.2 新增）',

  `parent_task_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '父任务 ID（系统模特模式转自拍照模式 re-vton 时关联原任务，v3.2 新增）',

  `credits_consumed` int NULL DEFAULT NULL COMMENT '本次 VTON 消耗的 credits 数（审计用）',

  `created_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  `updated_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',

  PRIMARY KEY (`id`) USING BTREE,

  INDEX `idx_user_accepted`(`user_id`, `accepted`, `created_at`) USING BTREE,

  INDEX `idx_task_round`(`task_id`, `round`, `outfit_index`) USING BTREE,

  INDEX `idx_user_created`(`user_id`, `created_at`) USING BTREE,

  INDEX `idx_parent_task`(`parent_task_id`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'AI 随心搭效果图入库（v3.2 分层保存：满意/不满意/未操作，2026-07-28）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `ai_task`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',

  `task_id` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '任务ID（UUID）',

  `user_id` bigint NOT NULL COMMENT '提交者用户ID',

  `shop_id` bigint NULL DEFAULT NULL COMMENT '店铺ID（AI模特任务才有，等于商家userId）',

  `item_id` bigint NULL DEFAULT NULL COMMENT '商品ID（AI模特单商品场景保留；多商品场景用item_ids）',

  `task_type` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '任务类型: MODEL/OUTFIT_PRODUCT/OUTFIT_AGENT',

  `status` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL DEFAULT 'PENDING' COMMENT '状态: PENDING/PROCESSING/SUCCESS/FAILED/TIMEOUT',

  `phase` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'v3 阶段标识: candidate/vton/null（旧版任务）',

  `input_params` json NULL COMMENT '输入参数JSON',

  `result_urls` json NULL COMMENT '结果图URL列表JSON（多商品链式VTON：N张中间图+1张最终图）',

  `outfit_items` json NULL COMMENT '搭配商品ID列表JSON',

  `item_ids` json NULL COMMENT '商家选定的商品ID列表JSON（AI模特多商品场景，发布时校验用）',

  `item_categories` json NULL COMMENT '各图对应品类列表JSON（前端标注用，如[\"上衣\",\"下装\",\"帽子\"]）',

  `cost_ms` int NULL DEFAULT NULL COMMENT '耗时毫秒',

  `error_msg` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '错误信息',

  `star_rating` tinyint NULL DEFAULT NULL COMMENT '商家五星评分（1-5，NULL 表示未评分）',

  `rating_tags` json NULL COMMENT '评分标签数组（如[\"质感好\",\"比例协调\"]）',

  `rating_note` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '评分备注',

  `reject_reason` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '拒绝原因（商家不满意时填写，≥20 字可奖励 1 credit）',

  `published_item_id` bigint NULL DEFAULT NULL COMMENT '已发布到商品主图的 itemId（NULL 表示未发布）',

  `saved_to_pool` tinyint NOT NULL DEFAULT 0 COMMENT '最终图是否已入系统模特图池（0=否, 1=是，≥3★ 时自动入池）',

  `enable_multi_agent` tinyint NOT NULL DEFAULT 0 COMMENT 'v4 是否启用多 Agent 决策（0=否, 1=是）',

  `overall_score` decimal(4, 3) NULL DEFAULT NULL COMMENT 'v4 多 Agent 综合评分（0.0-1.0，导演汇总 5 角色评估后给出）',

  `style_features` json NULL COMMENT 'v4 风格特征 JSON（5 角色 Agent 策划阶段输出的风格描述聚合）',

  `style_features_divergence` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'v4 风格分歧度（5 角色 Agent 输出差异程度，字符串形式）',

  `post_processed_image_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'v4 后处理后图 URL（图生图 API 接入后才有值，当前为 NULL）',

  `agent_evaluations` json NULL COMMENT 'v5 多 Agent 评估详情 JSON（5 角色评估，内部日志用）',

  `generation_mode` varchar(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'v5 生成模式: single（默认）/multi_outfit/multi_pose',

  `outfit_combinations` json NULL COMMENT 'v5 多换装组合 JSON（外层每元素一套搭配的 itemId 列表）',

  `combination_reasons` json NULL COMMENT 'v5 多换装组合推荐理由 JSON（与 outfit_combinations 等长）',

  `scene_results` json NULL COMMENT 'v5 多换装场景结果 JSON（每场景独立结果）',

  `pose_results` json NULL COMMENT 'v5 多姿势结果 JSON（每姿势独立结果）',

  `created_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  `finished_at` timestamp(0) NULL DEFAULT NULL COMMENT '完成时间',

  PRIMARY KEY (`id`) USING BTREE,

  UNIQUE INDEX `uk_task_id`(`task_id`) USING BTREE,

  INDEX `idx_user_type`(`user_id`, `task_type`, `created_at`) USING BTREE,

  INDEX `idx_shop_type`(`shop_id`, `task_type`, `created_at`) USING BTREE,

  INDEX `idx_status`(`status`, `created_at`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'AI任务记录' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `attr_template`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '属性模板ID',

  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '模板名称（如 服装通用属性模板）',

  `description` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '模板描述',

  `create_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  `update_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',

  PRIMARY KEY (`id`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '属性模板（EAV-模板定义）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `attr_template_attribute`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',

  `template_id` bigint NOT NULL COMMENT '属性模板ID',

  `attribute_id` bigint NOT NULL COMMENT '属性ID',

  `is_required` tinyint NOT NULL DEFAULT 0 COMMENT '此模板下是否必填（覆盖attribute.is_required）',

  `sort` int NOT NULL DEFAULT 0 COMMENT '排序',

  PRIMARY KEY (`id`) USING BTREE,

  UNIQUE INDEX `uk_template_attr`(`template_id`, `attribute_id`) USING BTREE COMMENT '模板-属性唯一',

  INDEX `idx_template`(`template_id`) USING BTREE,

  INDEX `idx_attribute`(`attribute_id`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '属性模板-属性关联表（EAV-模板内容）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `attribute`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '属性ID',

  `name` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '属性名称（如 领型/袖长/颜色/尺码）',

  `input_type` tinyint NOT NULL DEFAULT 1 COMMENT '录入方式：1=单选 2=多选 3=文本输入 4=数字输入',

  `unit` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '单位（如 cm/kg/度）',

  `is_sale_attr` tinyint NOT NULL DEFAULT 0 COMMENT '是否销售属性（影响SKU组合）：0=普通属性 1=销售属性',

  `is_required` tinyint NOT NULL DEFAULT 0 COMMENT '是否必填',

  `is_searchable` tinyint NOT NULL DEFAULT 0 COMMENT '是否可搜索/过滤',

  `sort` int NOT NULL DEFAULT 0 COMMENT '排序',

  `create_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  `update_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',

  PRIMARY KEY (`id`) USING BTREE,

  INDEX `idx_is_sale_attr`(`is_sale_attr`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '属性定义表（EAV-属性库）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `attribute_value`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '属性值ID',

  `attribute_id` bigint NOT NULL COMMENT '属性ID',

  `value` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '属性值（如 圆领/V领）',

  `sort` int NOT NULL DEFAULT 0 COMMENT '排序',

  PRIMARY KEY (`id`) USING BTREE,

  UNIQUE INDEX `uk_attr_value`(`attribute_id`, `value`) USING BTREE COMMENT '同一属性下属性值唯一',

  INDEX `idx_attribute`(`attribute_id`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '属性可选值表（EAV-属性值字典）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `category`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '分类id',

  `name` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '分类名称',

  `parent_id` bigint NULL DEFAULT 0 COMMENT '父分类id，0为顶级分类',

  `level` tinyint NOT NULL DEFAULT 1 COMMENT '分类层级：1-一级 2-二级 3-三级（支持多级树形分类）',

  `attr_template_id` bigint NULL DEFAULT NULL COMMENT '关联属性模板ID（该分类的商品使用此模板的属性集，NULL=无模板）',

  `sort` int NOT NULL DEFAULT 0 COMMENT '排序',

  `create_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  `update_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',

  PRIMARY KEY (`id`) USING BTREE,

  INDEX `idx_parent`(`parent_id`) USING BTREE,

  INDEX `idx_template`(`attr_template_id`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '商品分类表（支持多级层级+属性模板绑定）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `item`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '商品id（SPU id）',

  `name` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '商品名称（SPU名称）',

  `price` int NOT NULL DEFAULT 0 COMMENT '默认价格（分，对应默认SKU；具体价格查sku表）',

  `cost_price` int NOT NULL DEFAULT 0 COMMENT '成本价（分，用于利润统计；具体规格成本查sku表）',

  `stock` int UNSIGNED NOT NULL COMMENT '默认库存（向后兼容；实际库存=各SKU库存之和）',

  `image` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '商品主图（兼容字段；主图列表见main_images）',

  `category` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '类目名称（冗余字段，方便展示；规范关联用category_id）',

  `category_id` bigint NULL DEFAULT NULL COMMENT '类目ID（外键关联category.id，用于继承属性模板attr_template_id）',

  `brand` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '品牌名称',

  `sold` int NULL DEFAULT 0 COMMENT '销量',

  `comment_count` int NULL DEFAULT 0 COMMENT '评论数',

  `isAD` tinyint NULL DEFAULT 0 COMMENT '是否是推广广告，true/false',

  `item_type` tinyint NOT NULL DEFAULT 1 COMMENT '商品类别：1-普通商品 2-秒杀商品',

  `status` int NULL DEFAULT 2 COMMENT '商品状态 1-正常，2-下架，3-删除',

  `description` varchar(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '商品详细描述，前台商品详情页展示',

  `main_images` json NULL COMMENT '主图列表 JSON（如 [\"url1\",\"url2\",\"url3\"]，最多9张，第一张为默认主图）',

  `detail_images` json NULL COMMENT '详情图列表 JSON（如 [\"url1\",\"url2\",...]，商品详情页轮播）',

  `target_gender` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '适合性别：male/female/unisex',

  `care_instructions` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '养护说明（服装：30度以下机洗；茶叶：避光防潮；电子：避免进水）',

  `origin` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '产地（如 中国浙江/进口）',

  `weight` int NULL DEFAULT NULL COMMENT '重量（克，含包装）',

  `spu_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'SPU编码（商品编码，商家自定义）',

  `create_time` datetime(0) NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  `update_time` datetime(0) NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',

  `creater` bigint NULL DEFAULT NULL COMMENT '创建人',

  `updater` bigint NULL DEFAULT NULL COMMENT '修改人',

  `size_chart_id` bigint NULL DEFAULT NULL COMMENT '商品专用尺码表ID（NULL=按店铺+品类自动匹配；非NULL=针对偏码商品的专用绑定，方案C。放末尾便于向后兼容已有INSERT语句）',

  PRIMARY KEY (`id`) USING BTREE,

  INDEX `status`(`status`) USING BTREE,

  INDEX `updated`(`update_time`) USING BTREE,

  INDEX `category`(`category`) USING BTREE,

  INDEX `idx_category_id`(`category_id`) USING BTREE,

  INDEX `idx_item_type`(`item_type`) USING BTREE,

  INDEX `idx_spu_code`(`spu_code`) USING BTREE,

  INDEX `idx_target_gender`(`target_gender`) USING BTREE,

  INDEX `idx_status_sold`(`status`, `sold`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '商品表（SPU，标准产品单元）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `size_chart_reference`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',

  `shop_id` bigint NOT NULL DEFAULT 0 COMMENT '店铺ID（0=系统模板只读，>0=商家自己维护）',

  `category` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '品类：上衣/外套/下装/裤子/鞋/帽子',

  `gender` varchar(10) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '性别：male/female/unisex',

  `size_label` varchar(20) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '尺码标签：S/M/L/XL/XXL 或 38/39/40/41',

  `height_min` int NULL DEFAULT NULL COMMENT '身高下限(cm)',

  `height_max` int NULL DEFAULT NULL COMMENT '身高上限(cm)',

  `weight_min` decimal(5, 1) NULL DEFAULT NULL COMMENT '体重下限(kg)',

  `weight_max` decimal(5, 1) NULL DEFAULT NULL COMMENT '体重上限(kg)',

  `bust_min` decimal(5, 1) NULL DEFAULT NULL COMMENT '胸围下限(cm)',

  `bust_max` decimal(5, 1) NULL DEFAULT NULL COMMENT '胸围上限(cm)',

  `waist_min` decimal(5, 1) NULL DEFAULT NULL COMMENT '腰围下限(cm)',

  `waist_max` decimal(5, 1) NULL DEFAULT NULL COMMENT '腰围上限(cm)',

  `hip_min` decimal(5, 1) NULL DEFAULT NULL COMMENT '臀围下限(cm)',

  `hip_max` decimal(5, 1) NULL DEFAULT NULL COMMENT '臀围上限(cm)',

  `foot_length_min` decimal(4, 1) NULL DEFAULT NULL COMMENT '脚长下限(cm)',

  `foot_length_max` decimal(4, 1) NULL DEFAULT NULL COMMENT '脚长上限(cm)',

  `shoulder_width_min` decimal(5, 1) NULL DEFAULT NULL COMMENT '肩宽下限(cm)',

  `shoulder_width_max` decimal(5, 1) NULL DEFAULT NULL COMMENT '肩宽上限(cm)',

  `head_circumference_min` decimal(5, 1) NULL DEFAULT NULL COMMENT '头围下限(cm) —— 帽子品类用',

  `head_circumference_max` decimal(5, 1) NULL DEFAULT NULL COMMENT '头围上限(cm) —— 帽子品类用',

  `description` varchar(100) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '描述（如\"适合修身版型\"）',

  `sort_order` int NOT NULL DEFAULT 0 COMMENT '排序（尺码从小到大）',

  PRIMARY KEY (`id`) USING BTREE,

  INDEX `idx_shop_category_gender`(`shop_id`, `category`, `gender`) USING BTREE,

  INDEX `idx_shop_category_sort`(`shop_id`, `category`, `sort_order`) USING BTREE,

  INDEX `idx_category_gender`(`category`, `gender`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '尺码对照参考表（shop_id=0 系统模板只读，shop_id>0 店铺自维护）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `sku`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT 'SKU id',

  `spu_id` bigint NOT NULL COMMENT '关联的 SPU(item) id',

  `sku_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'SKU编码（商家自定义，如 SP1001-WHITE-M）',

  `name` varchar(200) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'SKU名称（如 白色 M码）',

  `price` int NOT NULL DEFAULT 0 COMMENT '价格（分）',

  `stock` int UNSIGNED NOT NULL DEFAULT 0 COMMENT '库存数量',

  `image` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT 'SKU图片（可覆盖SPU主图）',

  `spec_json` json NULL COMMENT '销售属性键值对 JSON（如 {\"颜色\":\"白色\",\"尺码\":\"M\"}）',

  `bar_code` varchar(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '条形码',

  `is_default` tinyint NOT NULL DEFAULT 0 COMMENT '是否默认SKU：1=是（对应item.price/stock） 0=否',

  `status` tinyint NOT NULL DEFAULT 1 COMMENT '状态：1=启用 0=禁用',

  `sort` int NOT NULL DEFAULT 0 COMMENT '排序',

  `create_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  `update_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',

  PRIMARY KEY (`id`) USING BTREE,

  UNIQUE INDEX `uk_spu_code`(`spu_id`, `sku_code`) USING BTREE COMMENT '同一SPU下SKU编码唯一',

  INDEX `idx_spu_id`(`spu_id`) USING BTREE,

  INDEX `idx_sku_code`(`sku_code`) USING BTREE,

  INDEX `idx_status`(`status`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'SKU表（库存量单元，具体规格商品）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `sku_attr_value`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',

  `sku_id` bigint NOT NULL COMMENT '关联的 SKU id',

  `attribute_id` bigint NOT NULL COMMENT '属性ID',

  `value` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '属性值（单选/多选存attribute_value.id；文本存实际值）',

  PRIMARY KEY (`id`) USING BTREE,

  UNIQUE INDEX `uk_sku_attr`(`sku_id`, `attribute_id`) USING BTREE COMMENT '同一SKU同一属性唯一',

  INDEX `idx_sku`(`sku_id`) USING BTREE,

  INDEX `idx_attribute`(`attribute_id`) USING BTREE,

  INDEX `idx_attr_value`(`attribute_id`, `value`) USING BTREE COMMENT '按属性筛选SKU用（如 查所有颜色=白色的SKU）'

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'SKU属性值表（EAV-SKU销售属性存储）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `spu_attr_value`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',

  `spu_id` bigint NOT NULL COMMENT '关联的 SPU(item) id',

  `attribute_id` bigint NOT NULL COMMENT '属性ID',

  `value` varchar(256) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '属性值（单选/多选存attribute_value.id的JSON如[\"1\",\"3\"]；文本/数字存实际值）',

  `create_time` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  PRIMARY KEY (`id`) USING BTREE,

  UNIQUE INDEX `uk_spu_attr`(`spu_id`, `attribute_id`) USING BTREE COMMENT '同一SPU同一属性唯一',

  INDEX `idx_spu`(`spu_id`) USING BTREE,

  INDEX `idx_attribute`(`attribute_id`) USING BTREE,

  INDEX `idx_attr_value`(`attribute_id`, `value`) USING BTREE COMMENT '按属性筛选SPU用（如 查所有领型=圆领的SPU）'

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = 'SPU属性值表（EAV-SPU普通属性存储）' ROW_FORMAT = Dynamic;

CREATE TABLE IF NOT EXISTS `system_model_image`  (

  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',

  `image_url` varchar(512) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NOT NULL COMMENT '模特图 URL（相对路径或完整 URL）',

  `uploader_user_id` bigint NULL DEFAULT NULL COMMENT '上传者用户ID（权限校验：仅创建者可修改/删除；source=2 平台运营时为 null）',

  `gender` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '性别: male/female',

  `skin_tone` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '肤色: fair/wheat/dark',

  `height` int NULL DEFAULT NULL COMMENT '身高（cm），150-200',

  `weight` int NULL DEFAULT NULL COMMENT '体重（kg），35-120',

  `age_range` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '年龄段: 18-25 / 26-35 / 36-45 / 46+',

  `body_type` varchar(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '体型: slim/standard/curvy/plus',

  `style_tags` json NULL COMMENT '风格标签 JSON（如 [\"通勤\",\"休闲\",\"欧美\"]）',

  `note` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci NULL DEFAULT NULL COMMENT '备注（≤50字）',

  `is_default` tinyint NULL DEFAULT 0 COMMENT '是否系统推荐默认图：1=是 0=否（is_default=1 的优先返回给 AI 随心搭兜底）',

  `source` tinyint NULL DEFAULT 0 COMMENT '来源: 0=商家上传 1=AI模特任务后保存 2=平台运营 3=AI自动生成',

  `is_active` tinyint NULL DEFAULT 1 COMMENT '是否启用（软删标记）：1=启用 0=下架',

  `created_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',

  `updated_at` timestamp(0) NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP(0) COMMENT '更新时间',

  PRIMARY KEY (`id`) USING BTREE,

  INDEX `idx_active_default`(`is_active`, `is_default`, `created_at`) USING BTREE,

  INDEX `idx_uploader_active`(`uploader_user_id`, `is_active`) USING BTREE,

  INDEX `idx_gender_skin_active`(`gender`, `skin_tone`, `is_active`) USING BTREE

) ENGINE = InnoDB  CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '系统模特图池（v2 统一池，全平台共用）' ROW_FORMAT = Dynamic;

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
