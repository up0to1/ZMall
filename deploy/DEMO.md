# 用 Docker 运行 ZMall 演示商城

需要 Docker Engine、Docker Compose v2、Python 3.11，以及可从命令行调用的 JDK `keytool`。在仓库根目录执行以下命令。示例使用 PowerShell；Linux 下将 `.venv/Scripts/python.exe` 替换为 `.venv/bin/python`。

```powershell
python -m venv deploy/.venv
deploy/.venv/Scripts/python.exe -m pip install -r deploy/requirements-tools.txt
deploy/.venv/Scripts/python.exe deploy/scripts/manage.py init-env
deploy/.venv/Scripts/python.exe deploy/scripts/manage.py --mode container prepare
deploy/.venv/Scripts/python.exe deploy/scripts/manage.py --mode container config
deploy/.venv/Scripts/python.exe deploy/scripts/manage.py --mode container up
```

首次构建会下载基础镜像、Java 和 Python 依赖。准备脚本会从 `deploy/demo` 加载空库结构和应用默认配置，生成本机专用的服务密码和 JWT 密钥。所有私有配置位于 `deploy/env/local.env` 和 `deploy/runtime/`。在同一台机器运行多个部署环境时，请检查端口和 Compose 资源是否已被使用。

| 页面 | 默认地址 |
| --- | --- |
| 商城 | http://127.0.0.1:18080 |
| 旧后台 | http://127.0.0.1:18081 |
| 商家工作台 | http://127.0.0.1:18082 |

演示买家为 `demo_buyer`，商家为 `demo_merchant`。对应密码分别取自首次生成的 `DEMO_BUYER_PASSWORD` 和 `DEMO_MERCHANT_PASSWORD`。首次数据库初始化会添加三个演示商品，每款均有服装示意图和两种不同价格的尺码。

```powershell
deploy/.venv/Scripts/python.exe deploy/scripts/manage.py --mode container smoke
deploy/.venv/Scripts/python.exe deploy/scripts/acceptance.py --mode container
```

第一条命令检查三个站点、网关搜索、服务注册和 AI 就绪状态。第二条命令使用演示账号读取商品、图片、规格、购物车和地址。安装可选的 Python 包 `websockets` 后，可在第二条命令末尾加 `--ws` 验证买家和商家 WebSocket 心跳。这些检查无需配置付费模型。真实试衣需要可用模型凭据、商品照片和检索数据。

### 可选 CAIH 模型

将服务地址、模型名和相应分组的密钥填入本机私有文件 `deploy/env/local.env`。准备和启动前，按 CAIH 模型目录核对密钥的模型授权。

| 用途 | 地址变量及值 | 模型与密钥变量 |
| --- | --- | --- |
| 对话与视觉 | `LLM_API_URL=https://token.caih.com/v1/chat/completions` | `LLM_TEXT_MODEL=qwen3.8-flash`、`LLM_VISION_MODEL=qwen3.8-flash`、`LLM_API_KEY` |
| 文本向量 | `EMBED_API_URL=https://token.caih.com/v1/embeddings` | 固定 `text-embedding-v4`、1024 维、`EMBED_API_KEY` |
| 消费者试穿与商家换装 | `QWEN_VTON_API_URL=https://token.caih.com/ali/api/v1` | `QWEN_VTON_MODEL=qwen-image-3.0`、`QWEN_VTON_API_KEY` |

独立换装网关的地址和密钥须成对配置。如果对话已切到 CAIH，其他百炼原生图像调用所用的百炼密钥填在 `QWEN_API_KEY`。迁移已有 Qdrant 索引时，先核对向量模型、维度及代表性检索结果。

[CAIH 接口文档](https://token.caih.com/docs)

```powershell
deploy/.venv/Scripts/python.exe deploy/scripts/manage.py --mode container down
```

停止命令保留演示数据卷，可在下次启动时继续使用。

### 中断与对账

- **赠送额度**以 Redis 中尚未到期的赠送批次为准。用户服务在余额操作和后台巡检时校正 MySQL 的 `free_credits`，保留历史累计赠送数。恢复备份时，Redis 和 MySQL 应来自同一恢复点。
- **随心搭生成**在扣额度前登记本轮任务。服务重启后，后台核对未结算任务；中断的生成会显示失败并退回已冻结额度。已成功的生成可重试确认结算。新提交的任务使用此流程。
- **余额支付**在扣款结果不明时主动查询钱包和订单。需人工复核的支付单可用下面的只读查询定位，随后按原支付单核对扣款、退款和订单明细。

```sql
SELECT id, biz_order_no, result_code, result_msg, reconcile_attempts, update_time
FROM `hm-pay`.pay_order
WHERE is_delete = 0 AND status = 5
  AND result_code IN ('BALANCE_MANUAL', 'BALANCE_CONFLICT')
ORDER BY update_time, id;
```
