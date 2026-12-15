# ZMall 部署指南

公开仓库提供应用源码、Compose 配置、演示图片及浏览器用例。**全栈需要另行准备与当前代码匹配的私有数据库文件和部署配置。** 仅克隆仓库无法从空库初始化，也不会自动生成可用的演示账号。

## 只有公开源码

准备 Node.js 22+ 和浏览器，从仓库根目录执行以下命令。用例读取本地静态页面并模拟接口，无需数据库或模型密钥。浏览器选择见[页面回归指南](../tests/browser/README.md)。

```powershell
npm ci
npm run test:browser
```

## 已有本机工作站

先用 `docker ps -a --filter label=com.docker.compose.project=zmall` 检查已有容器。沿用原工作站的环境变量、Compose 覆盖文件和卷，先恢复中间件，待健康检查通过后再启动业务服务与 Nginx。不要用公开目录覆盖完整部署目录，也不要删除现有数据卷。

| 页面 | 默认地址 |
| --- | --- |
| 商城 | http://127.0.0.1:18080 |
| 平台管理 | http://127.0.0.1:18081 |
| 商家工作台 | http://127.0.0.1:18082 |

实际端口以原部署为准。确认商城搜索和商品详情均能显示数据，再从仓库根目录执行 `npm run test:integration:zmall`。这一步需要可访问的真实网关和商品数据。

## 新建完整环境

从可信的本机完整工作区准备以下同版本资料，目录相对于仓库根目录。当前交易与售后功能需要 v14 数据库。

- `db/` 下的版本清单、迁移文件及配套业务表结构，或补齐对应的演示表结构目录 `deploy/demo/schemas/`。演示表结构不能代替迁移文件和清单。
- `deploy/db/`、`deploy/vendor/` 下的事务及中间件建表文件。
- `deploy/scripts/` 下的数据库初始化、版本管理及演示数据脚本（`init_db.py`、`database_versions.py`、`seed_demo.py`）。
- 本机环境配置、密钥以及完整部署指南。以上私有资料请留在本机。

资料齐备后使用完整工作区的部署流程。不要在只有公开源码的目录直接执行 `prepare`、`up` 或 `migrate-db`。涉及迁移和真实交易的测试也需要这些配套输入。

### 可选 CAIH 模型

将服务地址、模型名和相应分组的密钥填入本机私有文件 `deploy/env/local.env`。准备和启动前，按 CAIH 模型目录核对密钥的模型授权。

| 用途 | 地址变量及值 | 模型与密钥变量 |
| --- | --- | --- |
| 对话与视觉 | `LLM_API_URL=https://token.caih.com/v1/chat/completions` | `LLM_TEXT_MODEL=qwen3.8-flash`、`LLM_VISION_MODEL=qwen3.8-flash`、`LLM_API_KEY` |
| 文本向量 | `EMBED_API_URL=https://token.caih.com/v1/embeddings` | 固定 `text-embedding-v4`、1024 维、`EMBED_API_KEY` |
| 消费者试穿与商家换装 | `QWEN_VTON_API_URL=https://token.caih.com/ali/api/v1` | `QWEN_VTON_MODEL=qwen-image-3.0`、`QWEN_VTON_API_KEY` |

独立换装网关的地址和密钥须成对配置。如果对话已切到 CAIH，其他百炼原生图像调用所用的百炼密钥填在 `QWEN_API_KEY`。迁移已有 Qdrant 索引时，先核对向量模型、维度及代表性检索结果。

[CAIH 接口文档](https://token.caih.com/docs)

### 中断与对账

- **赠送额度**以 Redis 中尚未到期的赠送批次为准。用户服务在余额操作和后台巡检时校正 MySQL 的 `free_credits`，保留历史累计赠送数。恢复备份时，Redis 和 MySQL 应来自同一恢复点。
- **随心搭生成**在扣额度前登记本轮任务。服务重启后，后台核对未结算任务；中断的生成会显示失败并退回已冻结额度。已成功的生成可重试确认结算。新提交的任务使用此流程。
- **余额支付**在扣款结果不明时主动查询钱包和订单。需要人工复核时，请按原支付单核对扣款、退款和订单明细。
