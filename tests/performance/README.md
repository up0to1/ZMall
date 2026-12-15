# ZMall 性能测试

用 JMeter 5.6.3 打开对应计划。以下路径均以本目录为基准。

| 测试计划 | 用途 |
| --- | --- |
| [业务后端](ZMall_业务后端测试.jmx) | 商品秒杀、单用户限购、多用户抢购、优惠券领取 |
| [AI 功能](ZMall_ai功能测试.jmx) | 随心搭功能和并发请求，接入真实模型时可能产生费用 |

## 运行前

1. 在自己的测试环境准备演示用户并登录。复制 [CSV 模板](users_tokens.example.csv) 为 `users_tokens.local.csv`，保留表头，每行填入一个测试账号、密码和新签发的令牌。请勿使用生产账号。
2. 从本目录启动 JMeter 并指定 `-JCSV_FILE=users_tokens.local.csv`。在“用户定义的变量”中核对 HOST、PORT、商品或优惠券 ID，再核对 HTTP 请求路径与网关前缀。默认地址不一定对应本机 Docker 端口。
3. 只启用准备验证的线程组，先用单线程验证业务响应，再逐步增加并发。秒杀和领券会写入测试环境。

```powershell
jmeter -JCSV_FILE=users_tokens.local.csv -t "ZMall_业务后端测试.jmx"
```

CSV 路径相对于 JMX 文件。未指定 `CSV_FILE` 时，计划读取 `users_tokens_r1.csv`。新结果默认写入计划旁的 `runs/`，可通过 `-JRESULT_DIR` 更改。新生成的 `*.local.csv` 和 `runs/` 已忽略。

## 历史样本

[七轮压测汇总](reports/压测结果汇总.md) · [原始结果与响应明细](test-results/)

`users_tokens.csv` 和 `users_tokens_r1.csv` 至 `users_tokens_r3.csv` 是历史模拟数据，包含测试密码和已过期的 JWT，仅用于查看数据格式。复测时请使用新令牌。
