# 前端浏览器回归

从仓库根目录运行，使用 Node.js 22 以上版本。以下命令运行公开的 Playwright 用例。

```powershell
npm ci
npm run test:browser
```

用例针对改造版前端。默认读取仓库的 `zmall-nginx/html`；如果使用较早的公开页面，可先将 `ZMALL_BROWSER_HTML_DIR` 设置为配套工作区静态站点目录的绝对路径。使用 `npx playwright test --list` 可以单独检查用例发现。

Windows 默认使用本机 Edge，不下载浏览器。使用本机 Chrome：

```powershell
$env:PLAYWRIGHT_CHANNEL = 'chrome'
npm run test:browser
```

如果系统浏览器不能由当前命令会话启动，可显式指向已安装的 Chromium 可执行文件（不会下载浏览器）：

```powershell
$env:PLAYWRIGHT_EXECUTABLE_PATH = (Resolve-Path './tools/chrome-headless-shell.exe').Path
npm run test:browser
```

Linux/CI 默认使用 Playwright 管理的 Chromium，首次准备后执行统一门禁：

```sh
npx playwright install --with-deps chromium
npm run test:browser
```

需要观察交互时运行 `npm run test:browser:headed`；仅运行窄屏：`npm run test:browser -- --project=mobile`；仅调试一类行为：`npm run test:browser -- --grep "ambiguous debit"`。

## 执行范围

- `commerce.spec.cjs`：首页失败重试、键盘搜索及规范化关键词、SKU 禁用与重试、颜色/尺码选项、SKU 价格库存与加购/立即购买一致、评论分页服从服务端页数、无效 SKU 不能回退到 SPU 报价、搜索→详情→加购→购物车数量和金额→结算、刷新后用同请求键重试下单、菜单键盘/Escape 与宽度检查。
- `coupon.spec.cjs`：免费领券连续点击只发一个请求；模拟“服务端可能已提交、响应返回 503”的不确定结果，确认页面先保持 pending，再查询已领取数量并按服务端结果禁用领取。付费券模拟响应丢失后会跨刷新保留待核对状态，只有用户确认检查“我的订单”后才能再次创建订单。
- `payment.spec.cjs`：扣款 504 后先核对并保持禁用、已关闭的准备支付冲突、取消期间禁用支付、409 后刷新订单、两个真实标签页共享模拟服务状态后恢复原页。最后一项显式派发 `pageshow`，以覆盖无真实可见性切换的 headless 环境，不声称验证了浏览器 BFCache 的实际命中。
- `outfit.spec.cjs`：两种 AI 发起页的 MIME/10 MiB 校验、上传在途门禁、413 后重选、任务 FAILED、轮询 404 恢复以及异步失败后返回表单恢复草稿。
- `admin.spec.cjs`：403 保留身份并重试、401 清身份、商品保存失败保留输入重试、秒杀部分完成明确提示并恢复。
- `admin-replenishment.spec.cjs`：采购登记响应丢失后，在真实页面重新提交同一采购内容时复用幂等键，避免服务端重复创建采购单。
- `admin-stock.spec.cjs`：SKU 模式按规格显示门店库存；调整请求携带预期版本，响应丢失后重试复用同一幂等键，不回退到 SPU 汇总库存接口。
- `admin-ai-model.spec.cjs`：后台 AI 模特图生成页跨商品分页选择时保留已选项，并在确认后完整写回生成草稿；任务提交后留在工作台会完整清空旧草稿；商品和模特搜索遇到异常结果会清空旧卡片并支持重试；余额刷新只接受最新响应；模特图池“仅看我的”由服务端分页过滤，加载失败会清除旧卡片并支持重试。
- `admin-menu-smoke.spec.cjs`：逐个打开 19 个刷新版商家工作台页面，在桌面和手机视口检查脚本异常与横向溢出；使用隔离空数据响应，只做页面浏览，不提交业务写入。
- `legacy-admin.spec.cjs`：旧用户管理后台使用独立平台管理员会话；拒绝商家角色登录，并验证用户分页携带 Bearer JWT、冻结状态值为 0；永久删除只对已冻结普通用户开放，确认提示保留并匿名化订单/支付/资金流水，删除请求携带平台 JWT。

每条场景在 1280×900 和 390×844 两个项目执行。具体场景数以测试 runner 的本次输出为准。浏览器上下文按用例隔离，初始身份是合成 fixture；不模拟绕过真实业务鉴权来证明后端权限正确。

## 隔离与退出

测试服务器只监听 `127.0.0.1:18910`，只读本地页面；`/admin/` 映射刷新版后台，`/legacy-admin/` 映射旧后台，其余路径映射消费者门户。每个业务 API 必须由测试明确响应，漏写 fixture 会让测试失败；站外 HTTP 请求会被拦截。服务器不能把 `/api` 转发给真实网关，也不接受业务写入。用例不需要 Docker、真实账号、真实支付或模型密钥。

服务器由 runner 的 global setup 在同一进程启动，global teardown 关闭连接，无需 `taskkill`、`kill-all` 或关闭其他浏览器。若 18910 已被占用会直接报错，不接管已有服务。

## 证据与 CI

HTML 报告：`artifacts/frontend/report/index.html`，机器可读结果为 `artifacts/frontend/browser-results.json`。失败用例的截图、trace 和页面快照在 `artifacts/frontend/results/`；这些生成文件已忽略，不提交。`npx playwright show-report artifacts/frontend/report` 可打开报告，`npx playwright show-trace <trace.zip>` 可定位失败步骤。

`.github/workflows/frontend.yml` 在相关代码 push/PR 时执行 Node 行为测试与浏览器回归，失败使 job 失败并上传报告，支持手动触发。该配置落盘不等于 GitHub 上实际执行成功，也不自动设置仓库分支保护。

`.github/workflows/backend-inventory-http.yml` 使用 GitHub Actions 独立 MySQL 服务运行 SKU 库存 HTTP 集成测试。测试在随机命名的临时 schema 中建表、迁移、验证后删除；不会连接开发机或共享环境。工作流配置已写入本地仓库，云端是否成功运行仍需 GitHub Actions 实际记录证明。

本机有 Java 11 和 Maven 时，可在 ZMall 根目录指向**专用、可丢弃**的 MySQL 测试实例后执行同一用例：

```powershell
$env:ZMALL_TEST_MYSQL_URL = 'jdbc:mysql://127.0.0.1:33077/?allowMultiQueries=true&useSSL=false&allowPublicKeyRetrieval=true'
$env:ZMALL_TEST_MYSQL_PASSWORD = '<专用测试实例密码>'
mvn --batch-mode -f zmall/pom.xml -pl item-service -am `
  -Dtest=MerchantSkuStockHttpTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`MysqlFixture` 只接受 `127.0.0.1:33077`，创建并删除带随机后缀的 `zmall_test_inventory_*` schema。不要把 URL 改成共享或生产数据库。

`agent-browser 0.27.0`、`playwright-cli 0.1.22` 继续用于探索、定位和人工辅助检查；固定回归使用锁定为 1.56.1 的 Playwright Test，避免依赖某台机器的全局 CLI 或已有会话。当前 Codex 命令环境 CLI 仍报 CDP/Session closed，系统 Edge 的 Playwright runner 已可运行；不将此限制外推到用户终端。

这些是模拟 API 的真实 DOM 回归。真实服务端授权、数据库事务、消息延迟和真实模型输出必须另外联调，不由本报告代替。

真实环境验收见[联调说明](../live/README.md)。
