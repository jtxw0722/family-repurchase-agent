# Family Repurchase Agent

[![CI](https://github.com/jtxw0722/family-repurchase-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/jtxw0722/family-repurchase-agent/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-17%2B-blue)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-brightgreen)
![Release](https://img.shields.io/github/v/release/jtxw0722/family-repurchase-agent?display_name=tag)

> 本地优先的家庭复购助手，用家庭购买记录判断当前价格是否划算，并按库存估算给出补货提醒。

Family Repurchase Agent 面向猫砂、纸巾、洗衣液等家庭常购商品，提供购买记录管理、历史比价和库存估算。

## 核心能力

截图使用合成数据。

- **价格分析**支持查询历史最低价、中位价、均价和代表性记录，也可以输入当前报价或上传商品截图进行比价。

  ![猫砂报价与历史价格、代表性样本的对比](assets/screenshots/feature-price.png)

- **购买记录**支持手动录入、自然语言录入、订单截图识别和 CSV / Excel 导入。网页导入支持编辑预览并勾选要保存的明细。

  ![按关键词查询购买记录](assets/screenshots/feature-purchase-history.png)

  ![CSV 订单预览与勾选入库](assets/screenshots/feature-purchases.png)

- **库存与补货**按入库日期和消耗速度计算预计库存、耗尽日期和提醒日期。支持确认实际库存、从历史购买记录同步入库和延后提醒。

  ![预计库存、补货日期和消耗周期设置](assets/screenshots/feature-inventory.png)

- **归一化与复核**统一商品名称和计量单位，识别疑似重复和低置信样本。用户可维护匹配规则并重算历史记录。

  ![归一化规则库与历史样本重算预览](assets/screenshots/feature-normalization.png)

- **看板与报告**包含首页历史单价、补货提醒和月度 Markdown 价格报告。

  ![首页历史价格看板与补货提醒](assets/screenshots/feature-dashboard.png)

  ![生成的月度 Markdown 报告渲染预览](assets/screenshots/feature-monthly-report.png)

## 数据口径

- **价格基准**按归一化商品和可比单位统计，默认使用全家庭有效样本。比价结果附带样本量、代表性记录和风险提示，品牌、材质及 SKU 的可比性仍需结合实际商品核对。
- **订单归属**通过 `owner` 记录，用于溯源、查重和显式过滤。家庭价格基准不按归属人拆分。
- **库存估算**使用入库日期和分段消耗速度，以最后一次确认的实际数量为基准。购买记录可以单独补录，实际入库由用户确认。 [库存计算与迁移](docs/inventory-date-calculation.md)
- **模型职责**包括理解意图、提取订单信息和建议归一化规则。价格结论、重复判定和入库校验由后端业务规则完成。

## 网页复购助手

打开 [网页首页](http://localhost:8080/repurchase-demo/index.html) 可查看价格与补货看板，并使用购买记录、规则管理和订单导入等模块。聊天可以同时调用库存和比价工具，例如「猫砂 49.9 元 10 公斤，够用到周末吗？现在买划算吗？」

![网页复购助手问答，使用合成的猫粮购买记录进行比价](assets/screenshots/feature-assistant-chat.png)

- **报价截图**用于提取当前价格和规格，再与历史基准对比。
- **已购订单截图**先生成预览，支持在对话中补齐或更正字段。确认时可保存购买记录并同步符合条件的明细。若入库日期早于库存基准日等原因导致同步被拒，写入会回滚，可改为仅保存购买记录。
- **订单表格**可在网页上传 CSV / XLSX，预览、编辑后提交所选行。 [在线订单导入](docs/online-order-import.md)

网页聊天读取服务端环境变量或工作目录中的 `.env`。配置 `FAMILY_AGENT_ASSISTANT_BASE_URL`、`FAMILY_AGENT_ASSISTANT_MODEL` 和 `FAMILY_AGENT_ASSISTANT_API_KEY` 后重启应用。模型需支持 Chat Completions 的流式工具调用，截图识别还需支持图片输入。 [配置模板](.env.example)

## REST 与 MCP

**REST** 接口通过 OpenAPI 提供请求和响应字段。调用 `POST /api/tools/parse-order-image` 获取截图候选样本，确认后可用 `POST /api/tools/record-purchase` 保存购买记录，或用 `POST /api/inventory/record-sample?receiveInventory=true` 同步真实入库。 [OpenAPI](http://localhost:8080/swagger-ui.html)

**MCP** 通过 `http://127.0.0.1:8080/mcp` 提供 Streamable HTTP 接入，支持 Claude Code、Codex 和 OpenClaw。 [MCP 客户端接入](docs/mcp-clients.md)

| 工具 | 用途 |
|---|---|
| `compare_price` | 查询家庭历史价格基准，或比较当前报价 |
| `get_inventory` | 查询预计库存、剩余天数、耗尽日期和提醒日期 |
| `search_purchase_records` | 按关键词和可选条件检索原始购买记录 |
| `record_purchase` | 试算或保存结构化购买记录 |
| `import_file` | 从服务端允许目录导入 CSV / Excel |
| `generate_report` | 生成指定月份的 Markdown 价格报告 |

参数、返回字段和证据说明见 [MCP 工具契约](docs/tool_contract.md)。

<details>
<summary>查看 Claude Code、Codex 和 OpenClaw 的比价示例</summary>

**Claude Code**

![Claude Code 比价示例](assets/screenshots/claude-code-mcp-compare-price.png)

**Codex**

![Codex 比价示例](assets/screenshots/codex-mcp-compare-price.png)

**OpenClaw**

![OpenClaw 比价示例](assets/screenshots/openclaw-mcp-compare-price.png)

</details>

## 本地数据与模型配置

提示词统一放在 [src/main/resources/prompts](src/main/resources/prompts/README.md)，按场景和版本维护。修改后重新打包并重启服务。

- **SQLite 数据库**默认使用 `data/family-repurchase.sqlite`，月报输出到 `reports/`，路径相对于服务端工作目录。网页上传的订单文件在内存解析，确认后只保存所选行的业务字段。
- **订单截图解析**默认先尝试独立视觉模型，需要 `FAMILY_AGENT_PARSE_ORDER_IMAGE_MODEL_API_KEY`。调用失败时尝试本地 OCR，运行后端的主机需安装 `requirements-ocr.txt` 中的依赖。设置 `family-agent.parse-order-image.model.enabled=false` 可让订单截图解析仅使用本地 OCR。网页助手使用独立的聊天模型配置。 [应用配置](src/main/resources/application.yml)
- **模型调用**会将聊天问题、近期问答、相关工具结果或待识别的截图发送给配置的服务。归一化建议会发送筛选后的候选样本。仓库配置开启了本地 LLM 调试转储，目录为 `logs/llm-debug`，可用 `family-agent.llm.debug-log-enabled=false` 关闭。
- **远程接入**可通过 SSH 转发访问服务端的 MCP 回环地址。仓库提供 Jenkins 部署流程。GitHub Actions 验证构建和 MCP 握手。 [Jenkinsfile](Jenkinsfile) · [CI 配置](.github/workflows/ci.yml)

## 项目文档

- [前端结构](docs/frontend-structure.md)
- [库存计算与迁移](docs/inventory-date-calculation.md)
- [在线订单导入](docs/online-order-import.md)
- [MCP 客户端接入](docs/mcp-clients.md) · [MCP 工具契约](docs/tool_contract.md)

## 许可

本项目采用 [Apache License 2.0](LICENSE)。`examples/` 使用合成数据。
