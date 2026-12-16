# ZMall 演示商城

## 准备环境

安装 Docker Engine 或 Docker Desktop（Linux 容器）、Docker Compose v2 和 Python 3.11。首次构建需要访问镜像仓库、Maven、PyPI 和 GitHub。已安装 JDK 时使用本机 `keytool`，否则脚本通过 Maven 构建镜像生成 JWT 密钥。

下面的命令均在仓库根目录执行。Windows PowerShell 下可以直接使用虚拟环境的解释器。

```powershell
python -m venv deploy/.venv
deploy/.venv/Scripts/python.exe -m pip install -r deploy/requirements-tools.txt
deploy/.venv/Scripts/python.exe deploy/scripts/demo.py
```

Linux 或 macOS 下使用以下命令。

```bash
python3.11 -m venv deploy/.venv
. deploy/.venv/bin/activate
python -m pip install -r deploy/requirements-tools.txt
python deploy/scripts/demo.py
```

## 第一次登录

| 入口 | 用户名 | 本机密码变量 |
| --- | --- | --- |
| [商城](http://127.0.0.1:28080) | `demo_buyer` | `DEMO_BUYER_PASSWORD` |
| [商家工作台](http://127.0.0.1:28082) | `demo_merchant` | `DEMO_MERCHANT_PASSWORD` |
| [平台管理](http://127.0.0.1:28081) | `demo_admin` | `DEMO_ADMIN_PASSWORD` |

密码在 `deploy/env/demo.env` 中。请将它与 `deploy/runtime/demo/` 一起保留在本机。账号入库后，单独修改环境变量不会重置已有密码。演示管理员只在全新的演示库中创建。

启动脚本会检查三种身份的登录和读取权限，并验证商品图、规格、地址、购物车和已取消的样例订单。该订单没有付款，也不占用库存。脚本不会调用换装模型。

## 日常使用

以下命令中的 `python` 指刚才创建的虚拟环境解释器。

| 命令 | 用途 |
| --- | --- |
| `python deploy/scripts/demo.py prepare` | 生成配置并检查 Compose。端口冲突时，可先执行它，再编辑 `deploy/env/demo.env` 中的 `PORTAL_PORT`、`ADMIN_PORT`、`REFRESH_ADMIN_PORT`。 |
| `python deploy/scripts/demo.py` | 构建、启动并检查演示环境。重复启动保留已有数据。 |
| `python deploy/scripts/demo.py status` | 查看服务状态。 |
| `python deploy/scripts/demo.py check` | 复查初始样本和三种账号。主动删除样本或下架商品后，相关检查可能失败。 |
| `python deploy/scripts/demo.py stop` | 停止演示服务并保留数据卷。 |

## 浏览器验证

准备 Node.js 22+ 和[浏览器](../tests/browser/README.md)，先运行 `npm ci`。设置 `ZMALL_LIVE_URL` 为演示商城地址后执行 `npm run test:integration:zmall`。例如在 PowerShell 中运行以下命令。

```powershell
$env:ZMALL_LIVE_URL = 'http://127.0.0.1:28080'
npm run test:integration:zmall
```

浏览器会搜索商品、打开详情并对照接口检查价格、图片和 SKU。只想查看模拟接口的页面回归时，运行 `npm run test:browser:headed` 即可。

## 数据范围

[演示库结构](demo/baseline)对应公开版 v15，包含六个业务库及 Nacos、Seata 所需的表和触发器。[初始化脚本](scripts/init_demo.py)在空库中创建合成数据。已有匹配的演示库会跳过初始化，遇到其他版本或非空的未知库会停止。请勿将已有业务库挂到演示项目。

公开版使用 `zmall-demo` 独立网络和卷，三个 Web 端口仅绑定本机。开发环境 `zmall` 和历史迁移程序仍沿用各自的配置。演示脚本不需要开发数据库备份、私有版本清单或旧的迁移文件。

## 可选 CAIH 模型

将服务地址、模型名和相应分组的密钥填入本机私有文件 `deploy/env/demo.env`。准备和启动前，按 CAIH 模型目录核对密钥的模型授权。

| 用途 | 地址变量及值 | 模型与密钥变量 |
| --- | --- | --- |
| 对话与视觉 | `LLM_API_URL=https://token.caih.com/v1/chat/completions` | `LLM_TEXT_MODEL=qwen3.8-flash`、`LLM_VISION_MODEL=qwen3.8-flash`、`LLM_API_KEY` |
| 文本向量 | `EMBED_API_URL=https://token.caih.com/v1/embeddings` | 固定 `text-embedding-v4`、1024 维、`EMBED_API_KEY` |
| 消费者试穿与商家换装 | `QWEN_VTON_API_URL=https://token.caih.com/ali/api/v1` | `QWEN_VTON_MODEL=qwen-image-3.0`、`QWEN_VTON_API_KEY` |

独立换装网关的地址和密钥须成对配置。如果对话已切到 CAIH，其他百炼原生图像调用所用的百炼密钥填在 `QWEN_API_KEY`。迁移已有 Qdrant 索引时，先核对向量模型、维度及代表性检索结果。

[CAIH 接口文档](https://token.caih.com/docs)
