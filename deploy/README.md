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

```powershell
deploy/.venv/Scripts/python.exe deploy/scripts/manage.py --mode container down
```

停止命令保留演示数据卷，可在下次启动时继续使用。
