<h1 align="center">ZMall · 服装商城与 AI 随心搭</h1>

<p align="center">自研项目，ai功能从产品思考到Coding实现，专注于潮流服装穿搭的电商平台</p>

<p align="center">
  <a href="#gallery">页面预览</a> ·
  <a href="#ai-outfit">AI 随心搭</a> ·
  <a href="#features">功能清单</a> ·
  <a href="#architecture">系统架构</a> ·
  <a href="#stack">技术栈</a> ·
  <a href="#getting-started">本地运行</a> ·
  <a href="#testing">测试流程</a>
</p>

在 ZMall，你可以自己挑衣服，也可以从衣橱里选一件常穿的外套，让 AI Agent 按你的喜好、场合和预算搭一身。看过试穿效果，挑出还缺的几件，选好颜色和尺码就能加购下单。

商家在工作台管理商品、库存和订单，也可以用 AI 模特工具制作服装展示图。这部分还在调整中。

<a id="gallery"></a>

## 页面预览

[![ZMall 商城首页，按品类浏览在售服装](assets/screenshots/storefront.jpg)](assets/screenshots/storefront.jpg)

| 我的衣橱 | 虚拟试穿 |
| :---: | :---: |
| [![衣橱里的手提包、长裤、长裙和项链](assets/screenshots/wardrobe.jpg)](assets/screenshots/wardrobe.jpg) | [![红色连衣裙的全身试穿效果](assets/screenshots/try-on.jpg)](assets/screenshots/try-on.jpg) |
| **搜索「衬衫」** | **选择颜色和尺码** |
| [![衬衫搜索结果与分类、品牌筛选](assets/screenshots/search.jpg)](assets/screenshots/search.jpg) | [![白色短袖的价格、尺码和购买入口](assets/screenshots/product.jpg)](assets/screenshots/product.jpg) |
| **随心搭 · 面试穿搭** | **商家工作台 · 商品管理** |
| [![填写本次搭配的场景和预算](assets/screenshots/outfit.jpg)](assets/screenshots/outfit.jpg) | [![商家筛选商品、查看库存](assets/screenshots/workbench.jpg)](assets/screenshots/workbench.jpg) |

<sub>点击图片可查看原图。另见 <a href="assets/screenshots/merchant.jpg">商家登录页</a>。</sub>

<details>
<summary>截图来源</summary>

截图日期为 2026 年 11 月 30 日。首页、搜索、商品详情和商家登录页来自本机运行的商城。衣橱、搭配表单和商家商品列表使用演示数据。红裙试穿图取自项目已有的搭配结果。

</details>

<a id="ai-outfit"></a>

## AI 随心搭

> 下周要面试，想穿衣橱里那件外套。还缺什么？新买的加起来别超过 300 元。

在衣橱里选好外套，写下这次的要求，就能让随心搭帮你挑其余单品。也可以从商品详情页开始，看看正在浏览的衣服怎么搭。结果页会列出每件商品和需要花的钱。只想换双鞋时，可以保留其余搭配。

**预算只算新买的单品。** 衣橱里的外套原价 200 元，新选的裤子和鞋合计 250 元，这套就按 250 元算。「300 元以内」会排除超预算的组合，「300 元左右」则优先推荐价格接近的组合。你也可以设最低价或给出价格区间。

**这次的要求优先。** 你平时不喜欢红色，今天却想穿红色，随心搭就按红色找。没有合适的组合时，随心搭会提示你调整条件，原来的偏好仍然保留。

**采纳后会记下这套衣服和穿着场合。** 说「这次换掉」只影响眼前这套搭配。想改长期偏好，可以打开「我的穿搭记忆」，在那里也能纠正系统猜错的喜好，或关闭个性化推荐。清空浏览、加购等行为记录后，你主动填写的偏好仍会保留。

### 选搭逻辑

随心搭用 LangGraph 编排任务。Agent 先理解场景和预算，再从 Qdrant 检索候选商品。组合成套后，Agent 会检查搭配是否符合要求，核对商品价格与库存，最后调用换装模型生成试穿图。模型配置、商品图片和索引都会影响结果。

[穿搭编排](zmall-ai/ai-outfit/app/graphs/outfit_graph.py) · [任务与反馈](zmall-ai/ai-outfit/app/services/agent_service.py) · [记忆策略](zmall-ai/shared/memory_policy.py) · [记忆管理页面](zmall-nginx/html/zmall-portal/memory-settings.html)

<a id="features"></a>

## 功能清单

| 使用者 | 功能 |
| --- | --- |
| 买家 · 选衣 | 按分类、品牌、价格、颜色、尺码、风格和库存筛选商品。管理衣橱、试穿搭配、选规格加购。 |
| 买家 · 交易 | 领券、参与商品和优惠券秒杀、余额支付。按店铺查看包裹、确认收货、逐件评价和追评、申请退货退款。 |
| 买家 · 关注 | 关注店铺，在动态流查看更新。 |
| 商家 | 管理本店商品和 SKU 库存，按包裹发货，分批接收退货并退款。发布营销活动，查看销售额、复购率和退货情况。 |
| 平台管理员 | 审核入驻申请，管理商家和店铺，冻结或恢复经营，办理空店退店，处理投诉和售后申诉。 |

**商家入驻**需要先注册普通账号，再提交开店申请。平台审核通过后创建店铺，一个商家账号经营一家店。平台管理员身份由数据库授予，没有公开注册入口。

<a id="architecture"></a>

## 系统架构

三个站点由 Nginx 提供静态页面，API 请求经 Spring Cloud Gateway 鉴权和转发。Java 后端分为用户、商品、购物车、交易、支付、社交和经营统计七个服务。Python 服务负责选搭和试穿。商品变更和用户行为通过 RabbitMQ 传给 AI 服务。

```mermaid
flowchart TD
    UI["消费者商城 · 商家工作台 · 平台管理"] --> Nginx["Nginx"]
    Nginx --> GW["Spring Cloud Gateway"]
    GW --> Java["Java 业务服务"]
    GW --> AI["Python 穿搭与模特服务"]
    Java --> DB["MySQL<br/>业务数据"]
    Java --> Cache["Redis<br/>缓存与秒杀库存"]
    Java --> MQ["RabbitMQ<br/>商品与行为事件"]
    MQ --> AI
    AI --> Vector["Qdrant<br/>商品向量与用户记忆"]
    AI --> Model["模型服务<br/>推理与虚拟试穿"]
```

[前端页面](zmall-nginx/html) · [Java 微服务](zmall) · [Python AI 服务](zmall-ai) · [项目文档](docs)

<a id="stack"></a>

## 技术栈

| 模块 | 主要技术 |
| --- | --- |
| 商城与后台 | Vue 2、Element UI、HTML、CSS、JavaScript、Nginx |
| Java 后端 | Java 11、Spring Boot 2.7、Spring Cloud Alibaba、Gateway、OpenFeign、MyBatis-Plus |
| 数据与服务治理 | MySQL、Redis、RabbitMQ、Nacos（服务注册与配置）、Seata（分布式事务） |
| 穿搭与试穿 | Python 3.11、FastAPI、LangGraph、Qdrant |
| 构建、部署与测试 | Maven、Docker Compose、Node.js、Playwright、JMeter |

依赖版本见 [Java POM](zmall/pom.xml) 和 [Python 依赖清单](zmall-ai/requirements.txt)。

<a id="getting-started"></a>

## 本地运行

公开版自带一套演示数据库。首次启动会创建独立的 Docker Compose 项目 `zmall-demo`，生成演示账号、商品和订单。普通购物流程无需模型密钥。

### 用 Codex 启动

复制下面这段话给 Codex 即可。

```text
请把 https://github.com/up0to1/ZMall.git 克隆到本机并启动演示商城。已有匹配的工作区时直接复用，保留本地修改。
先读 README.MD 和 deploy/DEMO.md，检查 Docker、Compose v2、Python 3.11 和端口。
在独立虚拟环境安装 deploy/requirements-tools.txt，运行 python deploy/scripts/demo.py。
仅操作 zmall-demo，保留原有配置和数据卷。遇到端口冲突时为演示环境选择空闲端口。
等三个站点就绪，检查买家订单、商家商品和平台用户列表。用浏览器搜索商品并打开详情，核对价格和尺码。
最后告诉我实际访问地址、账号名、密码文件位置和检查结果。不要打印密码或调用付费模型。
```

### 手动启动

在仓库根目录使用 Python 3.11 虚拟环境执行以下命令。首次构建需要下载镜像和依赖。[环境准备与常用命令](deploy/DEMO.md)

```bash
python -m pip install -r deploy/requirements-tools.txt
python deploy/scripts/demo.py
```

| 入口 | 演示账号 | 可以先看什么 |
| --- | --- | --- |
| [消费者商城](http://127.0.0.1:28080) | `demo_buyer` | 搜索「上衣」，选尺码，查看示例订单 |
| [商家工作台](http://127.0.0.1:28082) | `demo_merchant` | 查看演示店的 3 件商品和 6 个 SKU |
| [平台管理](http://127.0.0.1:28081) | `demo_admin` | 查看用户和店铺，审核入驻申请 |

密码首次启动时随机生成，保存在本机 `deploy/env/demo.env`。再次启动会沿用原来的账号和数据。已有的 `zmall` 工作站仍使用自己的配置和端口。

演示库提供当前公开版所需的表结构和合成样本。开发库备份、历史迁移和模型密钥均不随仓库分发。

<a id="testing"></a>

## 测试流程

**1. 模块测试**　以余额支付为例，在仓库根目录运行以下命令。

```bash
mvn -f zmall/pom.xml -pl pay-service -am "-Dtest=BalancePaymentClaimTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

**2. 页面回归**　安装依赖后运行 `npm run test:browser`，覆盖尺码切换、结算重试和后台权限提示等场景。[查看 Playwright 用例](tests/browser)

**3. 真实服务联调**　演示服务启动后，先按[部署指南](deploy/DEMO.md#浏览器验证)设置 `ZMALL_LIVE_URL`，再运行 `npm run test:integration:zmall`。脚本会搜索商品、打开详情，并核对选中的 SKU、价格和图片。它只读取数据，下单、扣款和退货需要单独验收。[查看联调说明](tests/live)

**4. 并发测试**　按 [JMeter 指南](tests/performance/README.md) 配置目标地址、测试账号和线程数。秒杀测试除了看响应时间和成功率，还要核对库存变动和每个账号的购买数量。[查看七轮压测结果](tests/performance/reports/压测结果汇总.md)

<details>
<summary>查看用例列表或测试其他版本的页面</summary>

运行 `npx playwright test --list` 列出浏览器用例。默认读取当前仓库的静态页面，也可以用 `ZMALL_BROWSER_HTML_DIR` 指定另一份页面目录。独立的 Node 页面逻辑用例保留在完整开发工作区的 `tests/frontend/`。

</details>

---

<sub>早期后端设计参考了黑马商城 hmall、苍穹外卖和黑马点评。</sub>
