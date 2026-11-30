# ZMall · 服装商城与 AI 随心搭

自研项目，ai功能从产品思考到Coding实现，专注于潮流服装穿搭的电商平台

在 ZMall，用户可以自己挑衣下单，也可以让 AI Agent 参考衣橱里已有的单品和穿搭偏好，按场景与预算搭一套，再按颜色和尺码选购缺少的单品。从挑衣、试穿到下单，都在商城内完成。商家可在工作台管理商品、库存与履约，并使用仍在调整中的 AI 模特工具。

**[界面实拍](#gallery) · [AI 随心搭](#ai-outfit) · [功能清单](#features) · [系统架构](#architecture) · [技术栈](#stack) · [用 Codex 启动](#getting-started) · [测试流程](#testing)**

[![ZMall 商城首页，按服装品类浏览在售上衣](assets/screenshots/storefront.jpg)](assets/screenshots/storefront.jpg)

<a id="gallery"></a>

## 界面实拍

2026 年 11 月 30 日使用浏览器截取。首页、搜索、商品详情和商家登录来自本机运行的 ZMall。衣橱、搭配表单与商家商品列表使用当前页面和演示数据。换装图在当前结果页打开项目已有的红裙试穿成片。点击图片可查看原尺寸。

| 搜索「衬衫」 | 商品详情与尺码选择 |
| :--- | :--- |
| [![衬衫搜索结果，左侧显示分类和品牌筛选](assets/screenshots/search.jpg)](assets/screenshots/search.jpg) | [![白色短袖商品详情，展示价格、尺码和购买入口](assets/screenshots/product.jpg)](assets/screenshots/product.jpg) |
| **我的衣橱 · 管理已有单品** | **AI 换装 · 红裙全身效果** |
| [![衣橱页面中的手提包、长裤、长裙和项链](assets/screenshots/wardrobe.jpg)](assets/screenshots/wardrobe.jpg) | [![在随心搭结果页放大查看红色连衣裙的全身试穿效果](assets/screenshots/try-on.jpg)](assets/screenshots/try-on.jpg) |
| **AI 随心搭 · 填写本次搭配需求** | **商家工作台 · 商品列表** |
| [![使用演示数据填写搭配条件和面试场景](assets/screenshots/outfit.jpg)](assets/screenshots/outfit.jpg) | [![商家工作台中的商品筛选与库存操作，使用演示数据](assets/screenshots/workbench.jpg)](assets/screenshots/workbench.jpg) |

商家使用独立入口进入工作台。[查看商家登录页截图](assets/screenshots/merchant.jpg)

<a id="ai-outfit"></a>

## AI 随心搭

> 下周要面试，想穿衣橱里已有的外套，新买的单品控制在 300 元以内。

这是随心搭可以接收的一类需求。用户可以描述风格和场景、自己挑选单品，也可以从商品详情发起试穿。搭配结果保留商品关联，方便用户换掉一件、保存整套，或选择尺码后加购。

| 设计 | 用户能看到的效果 |
| --- | --- |
| 当前要求优先 | 用户平时不喜欢红色，今天明确选了红色，本次就按红色找。找不到符合条件的搭配时，提示用户调整。 |
| 只计算需购商品 | 衣橱里已有的外套不占本次预算。上下限与区间用于筛选，“300 元左右”用于排序。 |
| 采纳与长期偏好 | 采纳会记录这套搭配和场景。“这次换掉”只影响当前任务，明确要求记住的偏好可以用于以后推荐。 |

风格驱动的穿搭由 LangGraph 编排，使用 Qdrant 检索候选商品，再进行组合、自检和虚拟试穿。模型、图片与索引配置影响实际生成效果。[穿搭编排](zmall-ai/ai-outfit/app/graphs/outfit_graph.py) · [任务与反馈](zmall-ai/ai-outfit/app/services/agent_service.py) · [记忆策略](zmall-ai/shared/memory_policy.py)

<a id="features"></a>

## 功能清单

| 使用者 | 主要操作 |
| --- | --- |
| 消费者 · 选购与穿搭 | 按分类、品牌和价格筛选商品，选择颜色和尺码；从衣橱、商品详情或场景描述发起 AI 搭配，采纳、调整或加购。 |
| 消费者 · 交易与互动 | 管理购物车、领券、参与商品或优惠券秒杀、余额支付、按店查看包裹、确认收货与申请售后；关注店铺并在动态流查看更新。 |
| 商家 | 维护本店商品与 SKU 库存，处理分包发货、退货收货、营销活动，查看经营统计。 |
| 平台管理员 | 审核消费者提交的商家入驻申请，维护商家和店铺资料，处理经营冻结、恢复及符合条件的空店退店。平台管理员身份由数据库赋予。 |

<a id="architecture"></a>

## 系统架构

商城、商家工作台和平台管理端共用 Nginx 入口。Spring Cloud Gateway 负责鉴权与路由，Java 微服务处理交易和店铺业务，Python 服务负责穿搭推荐与虚拟试穿。

```mermaid
flowchart TD
    UI["消费者商城 · 商家工作台 · 平台管理"] --> Nginx["Nginx"]
    Nginx --> GW["Spring Cloud Gateway"]
    GW --> Java["Java 微服务：用户、商品、购物车、交易、支付、社交、经营统计"]
    GW --> AI["Python 服务：随心搭、商家 AI 模特"]
    Java --> DB["MySQL · 业务数据"]
    Java --> Cache["Redis · 缓存与秒杀库存"]
    Java --> MQ["RabbitMQ · 商品与用户行为事件"]
    MQ --> AI
    AI --> Vector["Qdrant · 商品向量与用户记忆"]
    AI --> Model["模型服务 · 推理与虚拟试穿"]
```

<a id="stack"></a>

## 技术栈

| 层次 | 技术与用途 |
| --- | --- |
| Web | Vue 2、Element UI、HTML / CSS / JavaScript 构建商城和后台页面；Nginx 提供静态文件与反向代理。 |
| Java 后端 | Java 11、Spring Boot 2.7、Spring Cloud Alibaba；Gateway 统一路由，OpenFeign 用于服务间调用，MyBatis-Plus 访问 MySQL。 |
| 服务治理与交易 | Nacos 用于服务注册与配置，Seata 协调跨服务事务，Redis 支撑缓存与秒杀预扣，RabbitMQ 传递业务事件和延迟消息。 |
| AI | Python 3.11、FastAPI、LangGraph、Qdrant 分别支撑运行环境、服务接口、穿搭编排与向量检索。 |
| 部署与验证 | Docker Compose 管理本机环境，Maven、Node.js、Playwright 和 JMeter 用于模块测试、页面回归、浏览器联调和压测。 |

具体依赖版本见 [Java POM](zmall/pom.xml) 和 [Python 依赖清单](zmall-ai/requirements.txt)。

<a id="getting-started"></a>

## 用 Codex 启动

将下面整段复制给 Codex，在准备部署的电脑上执行。完整开发工作区包含 `deploy/README.md`、本机 Compose 配置和六个 `db/hm-*.sql`。已有工作站使用 `zmall`。公开副本需要另外准备与当前页面配套的部署工具和本地输入。

```text
请帮我把 https://github.com/up0to1/ZMall.git 克隆到本机并部署运行，直接执行并验证结果。
1. 如果当前目录已有这个仓库，复用工作区并保留本地改动。先读 README.MD，核对 deploy/README.md 是否存在；
   若缺部署工具，列出所需目录并询问完整工作区的本机路径。工具齐备后读取部署指南；
   如果 Docker 里已有 zmall，再读 docs/deployment/workstation-docker-handoff-20261105.md。
2. 检查 Docker、Compose、项目工具链、端口和部署输入。已有 zmall 时复用当前实际生效的
   Compose 配置、覆盖文件和数据卷，只启动缺少的服务，避免新建第二套环境。
3. 新机器按部署指南的 dev-host 方式准备 zmall，启动中间件、Nginx 和本机业务服务。
   如果缺少 SQL、配置或密钥，列出准确文件名、放置位置和受阻服务，只让我提供本机路径。
   保留现有数据卷，凭据留在本机。AI 模型未配置时先验证商城，付费调用前单独询问。
4. 等待服务就绪。用浏览器打开商城、商家登录页和平台管理入口，在商城搜索一件商品并打开详情，
   确认页面显示商品、价格和规格。最后给出实际访问地址、各项验证结果及仍缺的输入。
```

本机工作站默认入口：[消费者商城](http://127.0.0.1:18080) · [商家工作台](http://127.0.0.1:18082) · [平台管理](http://127.0.0.1:18081)。这些地址在部署所在的电脑上访问。

<a id="testing"></a>

## 测试流程

| 顺序 | 怎样执行 | 验证什么 |
| --- | --- | --- |
| 1 · 模块测试 | 在仓库根目录按改动选择服务。例如改动支付后运行 `mvn -f zmall/pom.xml -pl pay-service -am "-Dtest=BalancePaymentClaimTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`。 | 先验证支付状态处理等业务规则，缩小出错范围。 |
| 2 · 页面回归 | 准备 Node.js 22+ 和浏览器，在仓库根目录执行 `npm ci`、`npm run test:browser`。[Playwright 浏览器用例](tests/browser) | 在桌面和手机视口用模拟接口验证切换尺码、结算重试和后台权限提示等交互。 |
| 3 · 真实服务联调 | 启动配套版本的本机 `zmall` 后执行 `npm run test:integration:zmall`。[Playwright 联调用例](tests/live) | 通过真实网关搜索商品、进入详情，对照接口核验选中 SKU、价格与商品图。下单、扣款与退货按各自场景单独验收。 |
| 4 · 性能测试 | 用 JMeter 打开业务后端或 AI 功能测试计划（开发工作区在 `tests/performance/`），核对目标地址、模拟用户 CSV 和线程数，再运行所选场景。 | 按场景查看成功率、响应时间及业务结果；秒杀场景还需核对库存和每人限购数量。 |

Playwright 用例和运行配置已公开。执行 `npx playwright test --list` 可查看用例。第 2 步针对截图中的改造版前端，公开分支中的旧页面与部分用例存在版本差异；可将 `ZMALL_BROWSER_HTML_DIR` 指向配套工作区的 `zmall-nginx/html`。独立的 Node 页面逻辑用例位于本地 `tests/frontend/`。

## 工程导航

| 源码或文档 | 从这里开始 |
| --- | --- |
| [前端站点](zmall-nginx/html) | 消费者商城、商家工作台和平台管理界面，由 Nginx 提供静态资源并转发 API 请求。 |
| [Java 微服务](zmall) | Gateway 统一鉴权和路由，七个业务服务负责用户、商品、购物车、交易、支付、社交和经营统计。使用 MySQL、Redis、RabbitMQ、Nacos 与 Seata。 |
| [Python AI 服务](zmall-ai) | FastAPI 提供穿搭与模特服务，共享模型客户端、向量检索与记忆组件。 |
| [浏览器回归](tests/browser) · [真实环境联调](tests/live) | 查找 Playwright 用例、执行条件和验收范围。 |
| [项目文档](docs) | 查看设计资料。完整开发工作区另附部署交接和专项验收记录。 |

早期后端设计参考了黑马商城 hmall、苍穹外卖和黑马点评。衣橱、穿搭推荐与按店履约围绕服装电商场景开发。
