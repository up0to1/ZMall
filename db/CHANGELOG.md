# ZMall 数据库迭代记录

## 2026-12-12 按明细回寄与分批退款 v8–v12

| 版本 | 迁移 | 用途 |
| --- | --- | --- |
| v8 | `037_return_payment_basis.sql` | 保存下单时的商品实付及优惠分摊依据 |
| v9 | `038_order_return_cases.sql` | 保存按订单明细发起的回寄售后单、进度和运单 |
| v10 | `039_return_case_receipts.sql` | 记录分批实收、退款金额、原支付凭证和幂等键 |
| v11 | `040_return_case_inventory.sql` | 关联退款批次与库存恢复，仅恢复有原始扣减凭证的 SKU |
| v12 | `041_return_case_inventory_review.sql` | 记录缺凭证的商家说明及平台结案审计 |

从 v7 按清单顺序应用五项迁移。历史订单缺少可信的逐行实付或 SKU 扣减凭证时进入人工核对。买家订单页仅展示已确认的分批退款金额。

## 2026-12-12 订单申诉与包裹操作记录 v7

新增 `036_order_support.sql`。物流与售后记录从启用后开始记载，历史包裹保留既有状态和运单信息。平台结案记录处理意见。退款和库存仍由原有售后流程操作。

## 2026-12-11 商品同步与购买评价 v6

追加 `034_item_sync_outbox.sql` 商品向量同步事件和 `035_review_lifecycle.sql` 独立评价约束。既有评价保留，历史 SKU 和订单明细允许为空。

## 2026-12-07 采纳搭配的幂等加购 v5

追加 `033_outfit_cart_receipts.sql`，账本键为 `hm-cart:20261207_01_outfit_cart_receipts`。
新表以消费者和搭配记录作为主键，与购物车写入同一数据库事务提交；重复采纳和响应丢失重试只确认原结果。
V5 依赖既有 V4 的购物车和交易业务事件迁移，原有迁移摘要保留。部署时已核对全部前置摘要，再登记新迁移及 `schema-version:v5`。

## 2026-12-01 业务推荐事件 outbox schema v4（已应用，本机开发环境）

默认 order 31 `hm-cart:20261201_01_cart_business_events`、order 32 `hm-trade:20261201_02_trade_business_events`，分别仅创建本库 `recommendation_business_outbox`，不读取或修改其他业务数据。追加 schema-version:v4，v1/v2/v3 与旧迁移键、路径及全部 checksum 不变；可选 Seata 仅 order 31 顺延至 33，仍为 opt-in。

本机维护窗口内完成私有备份、断网全库恢复演练及迁移锁校验后，已定向创建两库 outbox 并追加两条迁移和一条 v4 成功账本；UTC 2026-12-01 11:10:02（北京时间 19:10:02）。两项 SQL checksum 均为 `4413f7be8b0ad33087545e25b5530ed45be8083c9bac5f5800bbc8def275d145`，v4 为 `fa140d94f809b05dca99de9ad2f205893574125d2b910ebbb6d9fa68f65f8265`。旧键、checksum 和 applied_at 不变，没有重跑历史 SQL或接管已有表。created_at 支持待发正文 24 小时过期清空，无额外 TTL 列。

只读 `database_versions.py verify --live --include-seata-journal` 返回 schema_version=4、deployment=selected-plan-applied、ddl_complete=true、issues=[]。恢复采用完整 information_schema 结构语义指纹、全表行数及 CHECKSUM，覆盖字段、索引、约束、外键、分区及表选项；已验证实际结构篡改仍会阻断。前几次纯 DDL 文本比较因冗余字符集/约束排序差异拒绝时未执行源库 DDL。来源五服务随后联合构建部署，主环境浏览/加购/移除事件、排序及撤权清理验收通过；付款生产者有真实 Java/MySQL 证明回归，本轮未新增主库付款。详细范围见相邻 MallWork 的 `docs/remaining-capabilities-20261201.md`。

## 2026-11-30 来源推荐事件 schema v3（已应用，本机开发环境）

新增默认 order 30 `hm-user:20261130_02_recommendation_events`，仅创建 `recommendation_source_sync`、`recommendation_source_consent`、`recommendation_source_outbox`。SQL 逐字节来自 MallWork source_producer fixture，生命周期字段最终由主代理复核。追加 schema-version:v3，v1/v2 与历史迁移 checksum 不变；可选 Seata 清单序号顺延至 31，键与 checksum 不变。

已用 MallWork `scripts/deploy_recommendation_database.py` 定向执行；短停用户服务、同连接 named advisory lock、用户库私有备份及隔离恢复完整指纹检查通过后，仅建三表并追加迁移和 v3 两条成功账本。旧迁移和 v1/v2 摘要未改，未重跑 init_db 全量 SQL。使用既有 stage_approved_migrations 更新运行输入清单后，`database_versions.py verify --live --include-seata-journal` 返回 schema_version=3、deployment=selected-plan-applied、ddl_complete=true、issues=[]；实际执行时间取成功账本 applied_at。

恢复演练识别了衣橱 photo_url 既有 029 ALTER 与 dump 重建的冗余 CHARACTER SET 表示差异。仅在隔离恢复库重放已批准原 029 后，全部数据 CHECKSUM、列属性和完整 DDL 指纹严格匹配；原始 dump 未修改，源库未重放旧 SQL，其他差异仍阻断。复现步骤及摘要位于私有备份恢复回执。此数据库版本核验不代替个性化浏览、撤权和退款业务验收。

## 2026-11-17 本机 Docker 数据库版本 v1（11 月 19 日只读核对）

下表时间取自本机 MySQL 成功账本，不以 SQL 文件名中的日期推断部署时间。五项迁移均为 `applied`，校验值与版本清单一致。

| 实际部署时间（北京时间） | 迁移账本键 | 涉及表与变更 |
| --- | --- | --- |
| 11-17 16:44:03 | `hm-social:20261111_01_merchant_governance` | 新建商家入驻申请表 `merchant_application`、店铺治理表 `shop_governance` 和审计表 `merchant_governance_audit`；从 `shop` 为既有店铺补齐 ACTIVE 治理记录，不覆盖已有记录。 |
| 11-17 16:44:03 | `hm-trade:20261111_02_store_packages` | 新建 `order_store_package`，以订单和商家为唯一组合，记录分店包裹的状态、实付与已退金额及物流信息。 |
| 11-17 16:44:03 | `hm-trade:20261111_03_order_inventory_mode` | 为 `order` 增加库存模式 `inventory_mode`，默认 LEGACY；仅将能关联到 `sku_order_inventory` 的旧模式订单标为 SKU，不为缺少凭证的订单推算 SKU。 |
| 11-17 16:44:04 | `hm-trade:20261111_04_legacy_stock_release` | 新建 `legacy_stock_release`，按订单明细唯一记录旧库存模式释放的正数数量，保留商品级归属；本脚本不回填记录、不增加 SKU 库存。 |
| 11-17 17:15:03 | `hm-item:20261111_05_existing_item_cache_versions` | 从 `item` 中选取普通商品（`item_type=1`），向 `item_detail_cache_state` 补齐缺失的详情缓存版本标记，保留已有版本。 |

北京时间 **11-17 17:31:19**，成功账本另记 `schema-version:v1`，覆盖至上表最后一项。这是版本标记，不是第六项业务迁移。11 月 19 日使用 `deploy/scripts/database_versions.py status --live --include-seata-journal` 核对 [版本清单](version-manifest.json) 与在线账本：`schema_version=1`、`deployment=selected-plan-applied`、`ddl_complete=true`、`issues=[]`。此结果不代表历史库存例外已处置或业务写入已放行。

### 衔接前次记录：11 月 10 日同日后续迁移

北京时间 **11-10 13:04:50**，在下文委托登录迁移之后，`hm-social:20261110_02_shop_feed_publish_requests` 已部署并通过账本校验。新建 `shop_feed_publish_request`，以店铺和请求键为复合主键，保存发布内容摘要和对应动态 ID，供店铺动态发布幂等使用。

## 2026-11-10 MallWork 委托登录本机正式 Docker 部署（LOCAL formal，已应用；非云生产）

主协调线程报告本机现有正式 Docker 环境发布完成；这里的“正式”仅指 LOCAL formal，不代表云生产上线。本轮文档更新仅记录交接结果，没有执行容器、迁移或配置操作。完整步骤见主线程维护的 [MallWork 本机部署记录](../../MallWork/docs/platform-login-local-deployment-20261110.md)，私有实测证据见 [deployment-result.json](../../MallWork/data/verification/platform-login-deploy-20261110/deployment-result.json)；私有文件不得公开或提交。

来源 MySQL 为 101 表，成功迁移账本由 32 增至 33，仅增加 `hm-user:20261110_01_mallwork_delegated_auth`，既有账本未改动；文件/账本 SHA-256 仍为 `d11669c8f3356037c6b6f8dd725221dcae32fbc1dfef2296eebaffcf4bef5f8e`。账号权限版本触发器 1 个，待执行默认 DDL 为 0，XA 为 0。user-service 使用候选镜像 `sha256:da0ed0b8e2711fc8362da40f2cecc88f1875afadc284e5cb2b15626442a1e7ce` 且 healthy；其他原容器以相同 ID 恢复，中心版本 28 与新版 app healthy。

前端入口为 `https://localhost:5174`，项目 CA 已受信任于当前用户（CurrentUser）；ZMall 业务 HTTPS 使用规范主机 `127.0.0.1` 的 18480/18481/18482 端口，避免不同应用共用主机 cookie。正式环境本轮仅验证匿名访问、TLS 与来源 HMAC/nonce：针对不存在的会话 UUID 发送真实签名 TLS verify 得到 401，且对应 nonce 已持久化，确认签名被接受后会话被拒绝，而非完成账号登录。没有自动登录正式来源账号，没有正式三角色完整验收，没有模型调用；业务写入门禁保持 OFF。真实来源用户 ID、角色及登录落地须依 AGENTS 由用户手动验证，不得把隔离夹具的全角色通过计入正式环境验证。

既有隔离证据保留：源码 Java 109 项、部署工具 65 项、最小 live-JAR 补丁产物 60 项回归通过。上述数字属于发布前隔离验收，不表示在正式数据上重复执行；云生产发布未进行。

## 2026-11-10 MallWork 独立委托会话（源码与隔离验收记录；本机正式应用见上）

新增 `20261110_01_mallwork_delegated_auth.sql`，新增独立会话家族表、已用刷新摘要表及 `mallwork_auth_account_version` BEFORE UPDATE 触发器；复用来源签名与 nonce 表。触发器在今后账号密码、角色或状态发生变化时，原子推进 `authority_version`，并禁止版本倒退。因此冻结后恢复、角色或密码恢复原值，即使期间没有调用 verify/refresh，也不能恢复旧委托会话；下一次核验/刷新按版本变化拒绝。迁移不批量改写现有账号或店铺数据，不改变既有网页 JWT 的签发、过期、Redis 冻结/恢复行为。访问最多五分钟、家族绝对七天，当前密码摘要版本/authority_version/角色/状态实时核验。

最终 SQL 的文件与账本 SHA-256 均为 `d11669c8f3356037c6b6f8dd725221dcae32fbc1dfef2296eebaffcf4bef5f8e`，已同步 `version-manifest.json` 第 22 项默认 hm-user 迁移；清单共 23 项（22 默认 + 1 可选）。Java 来源/网关定向回归 109 项、部署工具测试 65 项通过；此处记录的是当时临时隔离数据库的验收阶段。后续经单独授权完成的本机正式应用见上节及主线程部署记录；不能据此推定云生产已发布。

当前部署版本以只读 `database_versions.py status --live` 为准。以下区分设计、可执行源码与部署证据；文件名日期仅是脚本标识，不能当作应用日期。

## 2026-11-09 共享环境恢复与在线交接

用户授权跨聊天协调后，对方确认没有正式迁移/发布在进行并停止共享环境操作。本轮仅启动 11 个现有 ZMall 容器，恢复前后容器 ID 与镜像摘要一致，不重跑迁移、不覆盖 user-service 后续镜像、不更换数据卷。用户服务模拟充值开关未启用。

北京时间 `2026-11-09 00:24:08` 只读复核：仍为 8 库、99 表、32 项成功账本、22 项 DDL，`selected-plan-applied`、issues 为空；中心 v27 完整性/外键检查通过，ZMall 业务副本与原始 inbox 为 0。13 个相关容器 healthy；真实商家目录、库存、补货、采购、收货查询均 200（28/28/28/0/0），补货按实保留 missing_policy，不填造经营规则。测试会话证据删除通过，历史库存审计仍 BLOCKED（20/2/2，孤立 SKU 113），6 张新增业务表仍为 0 行，真实业务写入保持关闭。

北京时间 `00:24:39` 已部署中心追加固定隔离文字的真实模型连通验证通过；模型与私有源 TLS 校验均开启，源代理命令路由 403。正式业务数据未发送给模型。完整写业务闭环以此前临时 MySQL/真实 Java 上的 18 次模型请求验收为证，不在正式库试写。恢复后的私有证据见相邻 MallWork 的 `data/verification/merchant-agent-deploy-20261108-02/handoff-20261109/`，备份和原迁移证据保留。

恢复后版本工具 33 项测试再次通过；MallWork 部署契约 5 项通过，补丁格式检查通过。本次没有重新执行全部 Java/前端套件，保留原验收结果与本次在线恢复检查的范围区别。

## 2026-11-08 正式部署与最终版本记录

本轮经用户明确授权短暂停机，备份并恢复演练后，在没有业务库连接的窗口通过原批准迁移入口执行两项 Agent SQL；连接重新出现时拒绝执行，没有绕过门禁。两项应用完成后为 8 库、99 张表、31 项成功账本。本轮没有执行业务写入或补造历史数据。

| 迁移 | 库 | 账本状态 | 实际应用时间 UTC | 账本 SHA256 |
| --- | --- | --- | --- | --- |
| `20261108_01_agent_replenishment_management` | hm-item | applied，本轮执行 | 2026-11-08T15:00:22Z | `5db75266ba660212a8040943d73c7970fc02dca0120cf1f223e8f3741a7e3a34` |
| `20261108_02_agent_command_ledger` | hm-item | applied，本轮执行 | 2026-11-08T15:00:22Z | `1416c4464361f7ca9c0f34cc4c9519eac2d31ce64fc51c647cadb2a2c9b07c6f` |
| `20261108_03_anonymous_user_anchor` | hm-user | applied，另一任务执行；本轮补登记并只读核验 | 2026-11-08T15:12:01Z | `ce42840564d9aa9e093d0d4be878262fbb34dd3e1a13ad62d7e9c548aab5171c` |

北京时间分别为 23:00:22、23:12:01。第三项调整匿名金融记录引用锚点，不归入本轮“仅新增 6 表”的迁移证明。本轮发现后未重新执行或回滚它；补齐遗漏的版本 manifest 和顺序回归测试，保持既有 21 项 SQL 摘要不变，仅增加该项并将 Seata opt-in 计划顺序移至 22。历史 Seata 实际应用时间不变。

最终只读核验时间 `2026-11-08T15:27:24Z`：当前源码、22 项 DDL manifest、dev-host staged bundle 和 32 项成功账本一致，`deployment=selected-plan-applied`、issues 为空。版本工具 33 项测试重新通过。未传入可信历史来源清单，钱包开账标记为 `recorded-unverified`，不能将 DDL 通过当作重新核验了旧数据来源。版本账本只记录成功应用，不伪造失败记录或执行顺序。

备份 `mysql-before.sql.gz` SHA256 为 `5ba3b5f375a150cd9fa8937123f2d8d8410ac51beef11c1e991fe56ef0164bbf`，覆盖 8 库及触发器、过程、事件；在无网络临时 MySQL 中完整恢复，93 张原表计数及完整校验值一致，再演练迁移到 99 表。正式应用两项 Agent SQL 后、恢复业务服务前的 91 张非版本原表计数及校验值不变，两张版本表各新增 2 项。后续正常权限查询会产生 nonce/授权审计记录，不能拿运行后的这些记录与停机快照要求全库完全相同。

对应 MallWork 正式中心 v24 → v27、完整性正常、外键 0 违规，27 张含店铺键原表中的非 ZMall 数据计数不变。正式前端 → 中心 → 签名 ZMall 查询已通过：目录/库存各 28 条，补货计算 28 条均为 `missing_policy`，采购/收货各 0 条，不填造经营策略。任务证据删除与匿名拒绝通过。新业务 6 表仍为空，agent/inventory 写入开关关闭、connector 无写 scope，历史库存切换仍 BLOCKED（20 笔旧订单、2 件缺 SKU、2 件汇总冲突；另有 113 个孤立 SKU）。

发布后最终真实 qwen-plus 自然语言闭环重跑通过：18 次请求、75.04 秒、1 passed，AgentScope → 鉴权中心 API → 签名 Java HTTP → 临时 MySQL，采购/收货/分配/库存调整和本人确认均执行成功。模型只接触隔离夹具，不发送正式业务数据；正式写入仍关闭。中心全量运营回归 496 passed、2 skipped。

本轮 item/gateway 发布与另一任务后续 user-service 镜像替换分别记录，不能用可变镜像 tag 覆盖交付范围。23:27 核验相关源端服务 healthy，随后另一聊天停止正式服务；2026-11-09 已协调恢复并重新通过在线核验，最新结果见首节，不沿用旧健康快照。恢复演练和本轮隔离验收容器已清理。本机私有证据与恢复说明位于相邻 MallWork 的 `data/verification/merchant-agent-deploy-20261108-02/` 和 `docs/merchant-agent-delivery-20261108.md`，备份和密钥不进入公共版本。后续回退须考虑第三项迁移及新增用户数据，不得自动全库覆盖旧备份。

## 2026-11-08 版本管理交付

已接入只读版本工具、审核清单与行为测试。新增本日 Agent 迁移之前的只读核验快照：MySQL 成功账本共 29 项，包含 8 个数据库基线、18 项默认迁移、1 项 Seata opt-in 迁移、演示种子与钱包开账标记。当时 verify 输出为 `selected-plan-applied`，19 项 DDL 摘要均匹配，钱包开账标记与已锁定来源清单匹配，issues 为空。该历史结论不包含彼时尚未部署的两项 Agent 迁移，不能沿用旧的完成状态；最新应用结果见首节。版本工具当前 33 项行为测试通过。

每项实际应用时间取自现有账本的 applied_at，展示时统一为 UTC。时间表示成功登记时刻，秒级记录可同时发生。完整设计仍包含受门禁约束的业务切换，当前库存切换保留 20 笔旧订单与两类商品例外。2026-11-08 用户确认保留历史例外并阻止不安全切换。

## Agent 发布前的部署迭代快照（历史）

核验日期为 2026-11-08，精确摘要见 version-manifest.json。实时查询使用下述命令。来源审计 JSON 保留在本机文档目录。

```powershell
& D:/CodingSoftware/Anaconda3/envs/codex-docs/python.exe -B deploy/scripts/database_versions.py verify --live --include-seata-journal --trusted-source-manifest docs/deployment/legacy-source-audit-20261026.json
```

| 顺序 | 数据库 | 迁移 | 分类 | 当前状态 | 账本应用时间 UTC |
| --- | --- | --- | --- | --- | --- |
| 1 | hm-item | 20261014_01_sku_inventory | default | applied | 2026-10-14T04:32:56Z |
| 2 | hm-trade | 20261014_02_trade_inventory_recovery | default | applied | 2026-10-27T05:49:11Z |
| 3 | hm-trade | 20261014_02a_return_receipts | default | applied | 2026-10-27T05:49:11Z |
| 4 | hm-trade | 20261014_02b_global_decisions | default | applied | 2026-10-27T05:49:11Z |
| 5 | hm-trade | 20261014_02d_checkout_requests | default | applied | 2026-10-27T05:49:12Z |
| 6 | hm-item | 20261016_01_catalog_revision | default | applied | 2026-10-27T05:49:12Z |
| 7 | hm-item | 20261017_01_item_detail_cache | default | applied | 2026-10-27T05:49:12Z |
| 8 | hm-item | 20261022_01_connector_nonce | default | applied | 2026-10-27T05:49:12Z |
| 9 | hm-trade | 20261022_01_connector_nonce | default | applied | 2026-10-27T05:49:12Z |
| 10 | hm-item | 20261022_02_connector_outbox_delivery | default | applied | 2026-10-27T05:49:12Z |
| 11 | hm-trade | 20261022_03_sales_facts | default | applied | 2026-10-27T05:49:13Z |
| 12 | hm-user | 20261025_02_source_authority_v21 | default | applied | 2026-10-27T05:49:14Z |
| 13 | hm-item | 20261027_01_v21_inventory_context | default | applied | 2026-10-27T05:49:17Z |
| 14 | hm-item | 20261027_02_outbox_delivery_backfill | default | applied | 2026-10-27T05:49:17Z |
| 15 | hm-user | 20261027_01_v21_balance_constraints | default | applied | 2026-10-27T05:49:17Z |
| 16 | hm-pay | 20261027_01_v21_pay_reconciliation | default | applied | 2026-10-27T05:49:19Z |
| 17 | hm-user | 20261027_04_wallet_credit_purchase | default | applied | 2026-10-27T05:49:19Z |
| 18 | hm-pay | 20261027_05_pay_confirmed_ledger_check | default | applied | 2026-10-27T05:49:19Z |
| 19 | seata | 20261014_02c_seata_decision_journal | opt-in | applied | 2026-10-28T09:13:51Z |

钱包开账标记的应用时间为 2026-10-27T05:55:16Z，源清单摘要核验通过。

## 设计版本

已存在的[最终设计文档](../docs/design/database-final-design.md)标注 v2.1 / 2026-10-26。它描述目标模型和验收边界，正文包含不同阶段的实施说明；不能将版本号直接登记为当前部署版本。对历史 SQL 的修正通过新前向迁移表达。

## 当前可执行迁移快照

来源：现有 `prepare.APPROVED_MIGRATIONS` 与 Seata opt-in；精确摘要见 `version-manifest.json`。下表是批准执行顺序，不是执行历史。

| 顺序 | 库 | SQL 标识（省略 .sql） | 分类 |
| --- | --- | --- | --- |
| 1 | hm-item | 20261014_01_sku_inventory | default |
| 2 | hm-trade | 20261014_02_trade_inventory_recovery | default |
| 3 | hm-trade | 20261014_02a_return_receipts | default |
| 4 | hm-trade | 20261014_02b_global_decisions | default |
| 5 | hm-trade | 20261014_02d_checkout_requests | default |
| 6 | hm-item | 20261016_01_catalog_revision | default |
| 7 | hm-item | 20261017_01_item_detail_cache | default |
| 8 | hm-item | 20261022_01_connector_nonce | default |
| 9 | hm-trade | 20261022_01_connector_nonce | default |
| 10 | hm-item | 20261022_02_connector_outbox_delivery | default |
| 11 | hm-trade | 20261022_03_sales_facts | default |
| 12 | hm-user | 20261025_02_source_authority_v21 | default |
| 13 | hm-item | 20261027_01_v21_inventory_context | default |
| 14 | hm-item | 20261027_02_outbox_delivery_backfill | default |
| 15 | hm-user | 20261027_01_v21_balance_constraints | default |
| 16 | hm-pay | 20261027_01_v21_pay_reconciliation | default |
| 17 | hm-user | 20261027_04_wallet_credit_purchase | default |
| 18 | hm-pay | 20261027_05_pay_confirmed_ledger_check | default |
| 19 | hm-item | 20261108_01_agent_replenishment_management | default，已部署 |
| 20 | hm-item | 20261108_02_agent_command_ledger | default，已部署 |
| 21 | hm-user | 20261108_03_anonymous_user_anchor | default，另一任务已部署 |
| 22 | seata | 20261014_02c_seata_decision_journal | opt-in，批准列表之后追加，历史已部署 |

目录还包含 `20261014_01_inventory_preflight.sql`、`20261025_01_source_identity_authority.sql`、`20261027_03_outbox_delivery_cleanup.sql`，均为未注册文件。前者包含可能返回业务行的诊断，本工具只哈希，不执行；后两者也不能因位于 migrations 目录就自动获得执行资格。新准入必须另经评审。

## 后续迭代要求

新增迁移按时间与用途命名，登记目标库、顺序及 default/opt-in 分类，并更新离线 manifest 和本记录。已应用 SQL 的修改由 checksum 校验拒绝，修正使用追加迁移。每轮记录失败测试、通过结果、备份恢复证据、部署核验时间及异常处置。账本保留成功时间，失败过程由私有执行日志记录。

部署语义核验、业务写入激活和历史异常处置分别跟踪于 MallWork 的 docker-database-legacy-migration 任务账。源端授权检查与库存写入之间的并发撤权条件继续作为真实写入启用门禁。

## 2026-11-08 Agent 业务数据归属迭代（设计记录，现已部署）

新增批准迁移 hm-item:20261108_01_agent_replenishment_management，计划顺序为 19。它为 ZMall 增加补货策略版本、幂等操作账本、采购单及行项目、采购收货分配；只新增表，不更改现有库存数量或历史订单。当前数据库版本仍以在线账本核验为准；部署前为 pending，实际应用时间见首节。MallWork 侧的 Agent 任务证据、本人确认和 ZMall 操作引用另由 MallWork schema 迭代管理。

### Agent 签名命令与提交授权（设计记录，现已部署）

新增批准迁移 `hm-item:20261108_02_agent_command_ledger`，计划顺序 20；当时 Seata opt-in 项顺延到 21，后续加入另一任务 03 后顺延到 22。
新增源端命令账本，绑定 connector、商家、操作者、本人确认标识和摘要、操作内容摘要、权威结果。
`/connector/v1/agent` 只接受已注册凭据的签名请求，写操作默认关闭。商品、库存、补货测算、采购和收货查询直接读取 ZMall；采购登记/取消、收货分配和库存写入使用同事务幂等账本。

权限中心签发绑定操作者、店铺、能力、用途、字段、操作键和决定标识的 HMAC 授权凭证，有效期 5 秒。
源端验证凭证并在事务提交前再次检查有效期，过期整笔回滚。撤权阻止后续签发；已经签发的短期凭证在其有效期内具有本次操作的授权效力。
确认后执行前仍必须重新取证。查证已提交结果只返回同一来源凭据、操作者和确认摘要绑定的记录。

### 本轮隔离验收与正式账本复核

2026-11-08：Java 源端授权目标测试重新编译通过；部署工具 153 passed、3 skipped、47 subtests passed。
MallWork 鉴权 API → AgentScope → 签名 Java HTTP → 临时 MySQL 的确定性业务及故障验收通过。
真实 qwen-plus 自然语言成功验收轮 19 次请求，覆盖源端查询/补货解释、采购登记、收货、分两次分配收货、库存盘点调整与本人确认；不是脚本模型结果。
跨服务权限及销量上游使用隔离协议夹具，权限中心实际签发和拒绝逻辑另有 Java 测试；不宣称整套现网容器已切换。

发布前正式账本历史快照：两项 Agent 新迁移当时为 pending，没有应用时间；新审核计划的 live status 为 incomplete，报告 runtime-bundle-drift 和 applied-after-gap（旧 runtime bundle 未含新计划，历史 Seata opt-in 已应用，新默认迁移未执行）。后续已备份、演练并受控应用，当前状态见首节，不能继续引用此历史快照作为现网未部署结论。
