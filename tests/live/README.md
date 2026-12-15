# 真实环境联调

从仓库根目录运行下列脚本。

## ZMall 真实只读联调

本地完整栈启动后可以单独运行 `npm run test:integration:zmall`。默认访问 `http://127.0.0.1:18080`，可用 `ZMALL_LIVE_URL` 指向另一台本机回环地址。该场景不使用 API fixture，只执行商品搜索、详情、`GET /api/skus/by-spu/{itemId}` 和商品图片读取；会校验详情页选中 SKU、价格与真实接口返回一致，并在存在其它可售规格时切换规格。它不会加购、下单、扣款、登录或调用 AI。

只有该 live 命令实际通过，才能把这些商品与 SKU 读取标记为已完成真实前后端联调；静态回归里的 API fixture 通过不等于真实服务通过。

## ZMall 旧后台真实用户管理联调

旧用户后台的真实写入验收会创建临时管理员和临时消费者，再经由真实登录、分页、编辑、冻结与永久删除流程操作。先按部署文档启动 `container` 模式的 `zmall-test` 全栈，并确认网关和 `ai-outfit` 就绪。脚本在写入前检查各服务的 Docker 标签、独立网络、MySQL/Redis/Qdrant 数据卷，以及两个 URL 是否都对应测试 Nginx 发布的本机端口。

```powershell
$env:ZMALL_ADMIN_LIVE_WRITE = '1'
$env:ZMALL_ADMIN_LIVE_URL = 'http://127.0.0.1:18081'
$env:ZMALL_PORTAL_LIVE_URL = 'http://127.0.0.1:18080'
$env:PLAYWRIGHT_EXECUTABLE_PATH = (Resolve-Path './tools/chrome-headless-shell.exe').Path
npm run test:integration:zmall-admin
```

使用与隔离 Compose 实际绑定一致的端口。测试依赖可执行 `docker` 的当前会话，且在结束时撤销临时管理员会话，只清理本次生成的账号和审计样本。若 AI 记忆服务不可用，删除会返回失败，临时消费者保持冻结，可在依赖恢复后重试。

可选 `ZMALL_ADMIN_LIVE_CHECKOUT_REPLAY=1` 覆盖真实下单响应丢失。在隔离环境启用持久下单幂等并让合成商品的 SKU 价格与商品汇总价不同。脚本会让第一笔真实下单成功提交，然后在浏览器拦截响应，刷新页面并重试。它核对两次请求使用同一请求键和正文、只产生一个订单、后端金额和明细使用规格价，以及改变请求正文时返回 `409`。

`ZMALL_ADMIN_LIVE_RETURNS=1` 单独跑退货审核。使用隔离演示买家、商家密码和三个隔离网页入口，准备一笔合成订单，验证买家取消和重新申请、商家拒绝、并发通过只成功一次及余额退款。叠加 `ZMALL_ADMIN_LIVE_SKU_RETURNS=1` 时，隔离的商品与交易服务都应开启 SKU 库存，配置一致的服务签名密钥，并启用已就绪的 Seata 决策日志。该模式从订单详情登记一件实际退回的合成商品，丢弃成功响应后刷新页面并重试，核对原幂等键、唯一收货单和实际库存恢复。

可选 `ZMALL_ADMIN_LIVE_FULFILLMENT=1` 覆盖搭配结算、钱包支付、履约、优惠券和新版商家工作台。`ZMALL_WORKBENCH_LIVE_URL` 指向隔离商家工作台的本机地址，默认 `http://127.0.0.1:18082`。从隔离 Compose 的私有配置读取合成账号密码，并分别传入 `ZMALL_TEST_DEMO_BUYER_PASSWORD` 和 `ZMALL_TEST_DEMO_MERCHANT_PASSWORD`。测试核对账号 ID，用合成搭配记录进入结算，验证实时规格价格和真实订单关联。在测试余额扣款提交后丢弃浏览器响应，再通过收银台核对订单已支付及数据库中只有一笔扣款流水。商家在工作台发货、上下架商品并读取利润趋势，通过真实 API 发布优惠券。买家在浏览器确认收货、领取免费券并用测试余额购券。该场景会留下测试搭配、已完成的订单、优惠券和流水，应使用可销毁的全新测试库。

`node tests/live/zmall-merchant-live.cjs` 用合成商家访问隔离工作台，验证尚未覆盖的菜单和真实接口。默认回环入口为 `http://127.0.0.1:28082`，使用 `ZMALL_TEST_DEMO_MERCHANT_PASSWORD`。可在命令后指定菜单键，只复测相应页面，例如 `dashboard ai-stats shop-profile`。设置 `ZMALL_MERCHANT_LIVE_ADDRESS_WRITE=1` 后，商家信息场景会新增、编辑、设为当前并删除一条合成发货地址。设置 `ZMALL_MERCHANT_LIVE_GOODS_EDIT=1` 后，`goods-edit` 场景会从商品编辑表单修改并还原一件合成商品的名称。

`ZMALL_MERCHANT_LIVE_CATEGORY_PERMISSIONS=1` 用于 `goods-category`，检查商家分类页只读，以及匿名和商家账号的写入请求会被网关拒绝。

隔离商品服务开启 SKU 库存模式并为演示商品准备缓存版本后，使用 `ZMALL_MERCHANT_LIVE_INVENTORY_WRITE=1` 和 `ZMALL_MERCHANT_LIVE_SKU_STOCK=1` 单独执行 `goods-stock`，从工作台调整并还原合成 SKU 的库存，同时检查请求的版本与幂等键。

在 `seckill-item seckill-coupon` 场景同时设置 `ZMALL_MERCHANT_LIVE_SECKILL_WRITE=1` 和 `ZMALL_MERCHANT_LIVE_SECKILL_PREHEAT=1`，可验证单条预热、清除及批量预热。另有 `node tests/live/zmall-seckill-live.cjs`，需设置 `ZMALL_SECKILL_LIVE_WRITE=1` 和隔离演示买家、商家密码。它会在隔离数据库推进合成活动的开抢时间，验证跨商家预热限制、券上下架、前台秒杀下单及免费抢券。商品订单生成后会取消并核对库存恢复。

加设 `ZMALL_SECKILL_LIVE_PAYMENT=1` 只跑商品和付费券的余额付款与商家退款场景。检查订单状态、余额和扣退款流水，并发提交退款时验证只成功一次。该模式保留合成订单和支付审计。

加设 `ZMALL_SECKILL_LIVE_TIMEOUT=1` 单独验证自动关单。隔离交易服务开启 `zmall.seckill-order-events.enabled`，将 `zmall.seckill-order-timeout-ms` 临时设为 `22000`，历史订单延迟消费者保持暂停。脚本通过页面提交商品和付费券秒杀，等待自动关单后检查商品库存、活动库存和钱包流水，并验证超时前生成的支付单返回 HTTP 409。请勿在共享环境缩短关单时间。

`ZMALL_MERCHANT_LIVE_MODEL_GENERATION=failure` 与 `ai-model-generate` 组合，用无模型凭据的隔离容器检查生成失败、工作台状态和积分回滚。使用 `fixture-success` 时，隔离 `ai-models` 容器需带 `com.zmall.test.model-provider=fixture` 标签，并通过只读挂载运行 `tests/fixtures/ai-model-provider.py`（`PYTHONPATH=/app:/app/ai-models`）。此模式使用本地替身验证生成结果落库、图片展示、积分结算及发布到商品详情图。两个模式都检查容器只连接内部测试网络。

其他写入场景在隔离环境按需开启。`ZMALL_MERCHANT_LIVE_INVENTORY_WRITE=1` 对应库存调整和采购，配合 `ZMALL_MERCHANT_LIVE_ALLOCATION=1` 与 `ZMALL_MERCHANT_LIVE_RECEIPT_KEY` 可分配预先入库的合成收货记录。`ZMALL_MERCHANT_LIVE_SOCIAL_WRITE=1` 对应店铺资料、推送和评价回复，评价夹具 ID 为 `900000001`。`ZMALL_MERCHANT_LIVE_COUPON_WRITE=1` 与 `ZMALL_MERCHANT_LIVE_SECKILL_WRITE=1` 分别对应普通优惠券和秒杀配置。`ZMALL_MERCHANT_LIVE_PASSWORD_WRITE=1` 只与 `change-password` 组合，使用独立合成账号 `demo_merchant_password`（ID `900000003`）。`ZMALL_MERCHANT_LIVE_MODEL_POOL_WRITE=1` 上传、编辑、隐藏并删除合成图片，不调用生成模型。

在真实商城上，脚本会登录临时消费者，收藏商品、加入购物车、创建隔离收货地址、浏览商品，并创建后取消一笔未支付订单。随后在旧后台冻结账号，用冻结前签发的 JWT 请求地址接口并核对网关返回 `401`，再执行永久删除。验收会直接查询 MySQL，确认个人记录和购物车已删除，订单与商品快照保留且归属已匿名化，物流行保留但收件人、目的地和物流追踪信息已清除。

脚本会为临时消费者在三类 Qdrant 集合写入合成向量，删除后直接查验三类记录归零，并验证 Redis 的删除标记。每次成功运行会留一条匿名取消订单作为审计记录。脚本拦截支付准备请求，并创建已关闭的零金额支付样本和零余额开户流水，用于检查两者保留且匿名化。脚本最后按本次唯一测试标识移除这两条样本。

AI 存储联调可单独执行。在隔离 Docker 网络内启动全新、无业务数据的 Redis 和 Qdrant，分别使用网络别名 `erasure-redis` 和 `erasure-qdrant`。在带项目依赖的 AI 容器中设 `REDIS_HOST=erasure-redis`、`QDRANT_HOST=erasure-qdrant`、`ZMALL_TEST_ERASURE_STORAGE=1`，以当前 `ai-outfit` 源码执行 `python -m unittest discover -s tests -p 'test_user_memory_erasure*.py' -v`。测试通过 FastAPI 请求触发删除，直接查询两个存储验证目标用户数据已清除，其他用户和商品向量仍保留。测试结束后销毁这两个临时存储实例。

## ZMall 模拟钱包充值真实联调

该测试在真实本机 ZMall 前端和后端上注册一次性消费者，提交 1 元模拟充值；测试代理会让后端成功入账后丢弃第一次 HTTP 响应，再用同一幂等键重试。验收会检查个人中心提示、账户余额和唯一充值流水。脚本结束时只清理它创建的随机账号及对应充值流水，不调用支付渠道，也不涉及真实资金。请只对本机隔离开发环境运行：

```powershell
$env:ZMALL_WALLET_LIVE_WRITE = '1'
$env:ZMALL_WALLET_LIVE_URL = 'http://127.0.0.1:18080'
$env:PLAYWRIGHT_EXECUTABLE_PATH = (Resolve-Path './tools/chrome-headless-shell.exe').Path
docker compose --profile business --project-name zmall --project-directory deploy --env-file deploy/runtime/workstation/compose.env -f deploy/runtime/workstation/compose.json -f deploy/runtime/workstation/merchant-agent.compose.json -f tests/fixtures/compose.wallet-recharge-test.yaml up -d nacos gateway user-service portal
npm run test:integration:zmall-wallet
```

测试覆盖期间，覆盖文件会将 `wallet.simulated-recharge-enabled` 临时打开。验证完毕后，先在不带该覆盖文件的情况下重新创建 `user-service`，恢复默认关闭设置：

```powershell
docker compose --profile business --project-name zmall --project-directory deploy --env-file deploy/runtime/workstation/compose.env -f deploy/runtime/workstation/compose.json -f deploy/runtime/workstation/merchant-agent.compose.json up -d --no-deps --force-recreate user-service
```

重新创建 `user-service` 后，只恢复测试前明确记录为停止的服务；不要盲目停止 Compose 列出的服务。若 ZMall Docker 服务正由 Mall Work 或其他共享联调任务使用，先与该环境负责人协调，不要执行上面的 Compose 启动、重建或停止命令。覆盖文件位于 `tests/fixtures/compose.wallet-recharge-test.yaml`，只应用于本机独占验收；禁止用于生产或共享部署。该脚本需要本机 `zmall-mysql-1` 与 Docker Desktop 可访问；清理使用带随机账号、业务键、金额及余额条件的精确 SQL，若实际数据与脚本预期不符会拒绝删除。

## 真实工作站验收

- `node tests/live/workstation-live.cjs` 验证本机商城的商品、规格和图片，以及 Mall Work 公开选购、登录入口和服务健康。Mall Work 默认地址为 `http://localhost:5174`。
- `ZMALL_FORMAL_ERASURE_WRITE=1` 时，`node tests/live/zmall-formal-erasure-live.cjs` 在本机正式栈注册合成消费者，验证 Mall Work 委托登录、长期偏好和退出，再验证 ZMall 平台冻结、永久删除以及匿名审计记录。临时平台身份仅从本机数据库赋予，结束后恢复普通角色并冻结。
- `node tests/live/zmall-cross-shop-refund-live.cjs` 仅接受端口 `28080` 和隔离测试卷。使用两个已入驻商家的合成 SKU 商品，单价分别为 100 分和 200 分。通过任务环境传入 `ZMALL_LAB_MERCHANT_ONE`、`ZMALL_LAB_MERCHANT_TWO`、`ZMALL_LAB_MERCHANT_ID`、`ZMALL_LAB_PRODUCT_ONE`、`ZMALL_LAB_PRODUCT_TWO`、`ZMALL_LAB_BUYER_NAME`、`ZMALL_LAB_BUYER_ID` 和 `ZMALL_LAB_BUYER_PASSWORD`。买家需要合成余额和默认地址。隔离商品与交易服务同时开启 SKU 模式，并使用同一份私有库存签名密钥。脚本用真实支付页扣减钱包，检查一包退款、重复收货的幂等、回库以及另一包的履约。

设置 `PLAYWRIGHT_EXECUTABLE_PATH` 指定本机 Chromium。测试运行产生的账户、订单和审计数据使用合成值。
