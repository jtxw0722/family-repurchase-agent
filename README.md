# Family Repurchase Agent

[![CI](https://github.com/jtxw0722/family-repurchase-agent/actions/workflows/ci.yml/badge.svg)](https://github.com/jtxw0722/family-repurchase-agent/actions/workflows/ci.yml)
![Java](https://img.shields.io/badge/Java-17%2B-blue)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.x-brightgreen)
![Release](https://img.shields.io/github/v/release/jtxw0722/family-repurchase-agent?display_name=tag)

> 本地优先的家庭复购品价格决策 Agent，基于 Java、Spring Boot、SQLite 和 MCP Server 构建，可供 Claude Code、Codex、OpenClaw 等 Agent Host 通过 MCP 调用。

**Family Repurchase Agent** 面向猫砂、纸巾、洗衣液等家庭高频复购品，核心问题不是“花了多少钱”，而是：

> 这个价格现在值不值得买？

系统会将不同规格、不同单位、不同包装形式的商品价格归一化为单位价格，并结合本地历史购买记录计算价格基准线，判断当前价格是否值得购买。价格结论基于后端工具返回的单位价格、历史基准线、样本数量、evidence 和 warnings，而不是让 LLM 凭常识猜测。

---

## 核心能力

* CSV / Excel 订单文件导入
* 自然语言 / 手动购买记录录入
* SQLite 本地存储
* 商品名称归一化规则库维护
* LLM 辅助规则维护建议：从历史购买记录筛选候选商品，建议新增规则或关键词
* 人工复核与规则库维护闭环，避免低置信结果直接污染价格基准
* 异常样本人工复核
* 规格解析与单位价格计算
* 当前价格与本地历史价格对比
* 历史价格基准线查询
* 重复记录检测与手动录入防御
* 购买记录溯源：`shopName`、`note`、`sourceText`
* Markdown 复购品价格报告
* REST Tool API 和内嵌 MCP Server，共用一个 Spring Boot JAR
* Claude Code / Codex / OpenClaw 的 MCP 接入说明

---

## 技术栈

| 类型 | 选型 |
|---|---|
| 语言 | Java 17+ |
| 框架 | Spring Boot 3.x |
| 数据库 | SQLite |
| 文件导入 | Apache Commons CSV / Apache POI |
| 测试 | JUnit 5 |
| 构建 | Maven |
| Agent 集成 | Spring AI MCP Server / Streamable HTTP |

---
## 工程化与部署

项目支持本地 Jenkins CI/CD 流水线，用于自动化构建、验证和部署。

当前 Pipeline 覆盖：

* 构建包含网页、REST API 与 MCP Server 的 Spring Boot JAR
* 将应用 JAR 上传到轻量云服务器
* 通过 systemd 重启应用服务

GitHub Actions 会启动同一份 JAR，验证 MCP 握手、工具列表和库存工具。

部署方案采用本地 Jenkins + 远程轻量服务器的方式：Jenkins 运行在 Windows 本地 PC，负责构建和发布；云服务器只运行 Spring Boot 后端，服务监听 `127.0.0.1:8080`，通过 SSH Tunnel 提供本地安全访问。

---

## 架构

```text
网页 / API 客户端          MCP 客户端
        ↓                     ↓
┌────────────────── Spring Boot ──────────────────┐
│   前端静态资源和 REST /api/...    MCP /mcp        │
│                ↓                   ↓             │
│           Application Service / Domain          │
│                       ↓                          │
│                     SQLite                       │
└──────────────────────────────────────────────────┘
```

REST 和 MCP 各自处理协议和参数校验，然后在同一进程调用同一套应用服务与 SQLite。MCP 工具按业务用例显式注册。

REST Tool API 仍作为后端内部工具入口保留：

- `/api/tools/import-file`
- `/api/tools/parse-order-image`
- `/api/tools/record-purchase`
- `/api/tools/compare-price`
- `/api/tools/generate-report`
- `/api/tools/review-items`
- `/api/tools/review-items/{id}/apply`
- `/api/tools/normalization-library`
- `/api/tools/normalization-rule-suggestions`
- `/api/tools/normalization-llm-tasks/{taskId}`
- `/api/tools/purchase-records/search`

`owner` 统一表示订单归属人，用于溯源、检索过滤和重复检测辅助。默认价格基准、比价分析和归一化规则维护均使用全家庭样本；只有在明确传入 owner 过滤条件的检索、复核、规则建议候选或规则回填场景中，才会缩小到指定订单归属人的样本范围。

MCP tools：

- `import_file`
- `record_purchase`
- `compare_price`
- `search_purchase_records`
- `generate_report`

---

## 快速开始

环境要求：

```bash
java -version
mvn -version
```

需要 JDK 17+ 和 Maven 3.8+。

运行测试：

```bash
mvn test
```

打包并启动后端：

```bash
mvn package
java -jar target/family-repurchase-agent.jar
```

默认本地目录：

```text
data/family-repurchase.sqlite
data/inbox/
reports/
```

OpenAPI：

```text
http://localhost:8080/swagger-ui.html
```

### 网页复购助手

在服务端环境变量或工作目录下的 `.env` 中填写 `FAMILY_AGENT_ASSISTANT_BASE_URL`、`FAMILY_AGENT_ASSISTANT_MODEL` 和 `FAMILY_AGENT_ASSISTANT_API_KEY`，重启应用后打开 `http://localhost:8080/repurchase-demo/index.html` 即可进入复购助手首页。切换到其他功能页后，可以通过右下角的浮球展开或收起同一个会话；点击顶部品牌区可返回首页。Base URL 填写模型服务的基础地址，应用会拼接 `/chat/completions`。

网页通过 `POST /api/assistant/chat/stream` 提交问题和最近四轮问答，模型需支持 Chat Completions 的流式函数调用。聊天复用应用的全部六个 MCP 工具，支持查库存、比价、查购买记录、录入购买、导入文件和生成月报。聊天消息及回答所需的工具结果会发送给配置的模型。

- 「我买过几次鲜朗猫粮？」按品牌和商品检索原始购买记录，以总匹配条数回答。
- 「猫砂 49.9 元 10 公斤，够用到周末吗？要不要现在买？」查询库存和历史比价。
- 「帮我记一笔，猫砂 49.9 元 10 公斤」先预览，点击「确认录入」后保存。
- 点击「上传截图」，选择已购买的订单截图。助手优先使用聊天模型识别，识别调用失败时走原有订单截图流程。核对商品、实付金额、总量、单位和购买日期后，点击「确认保存并同步库存」。待复核或疑似重复的明细按既有规则保留为待复核记录。
- 「导入 examples/sample_orders.csv」核对路径后点击「确认导入」。路径相对于服务端工作目录，并受导入目录配置限制。
- 「生成 2026 年 5 月的复购报告」在服务端生成 Markdown 报告，聊天显示报告路径和统计摘要。

首页历史价格看板按品类展示归一化商品的最低、中位和最近购买单价，使用规则标准单位下的有效人民币样本。补货看板沿用库存模块的提醒日期和延后设置，分为「马上需要补货」和「需要补货」。

---

## REST 示例

### 导入文件

```powershell
curl -X POST "http://localhost:8080/api/tools/import-file" `
  -H "Content-Type: application/json" `
  -d "{\"filePath\":\"examples/sample_orders.csv\",\"owner\":\"jtxw\"}"
```

### 解析订单截图候选样本

```powershell
curl -X POST "http://localhost:8080/api/tools/parse-order-image" `
  -H "Content-Type: application/json" `
  -d "{\"imagePath\":\"data/inbox/screenshots/order-001.png\",\"owner\":\"jtxw\",\"platform\":\"pdd\",\"parseMode\":\"order_screenshot\",\"dryRun\":true}"
```

`parse_order_image` 只返回结构化候选样本，不直接写入 `purchase_records`。用户确认后，应调用现有 `record_purchase`，或后续规划中的 `record_sample` 正式入库。

### 本地 OCR 配置

`parse_order_image` 默认不会启用真实 OCR。未配置 OCR 时，接口会返回“OCR 未启用”的错误，避免误上传或误处理真实订单图片。

### 视觉模型识别配置（可选）

`parse_order_image` 默认不调用外部模型。需要使用视觉模型识别订单截图时，可以显式开启：

```yaml
family-agent:
  parse-order-image:
    model:
      enabled: true
      provider: openai-compatible
      base-url: ${FAMILY_AGENT_PARSE_ORDER_IMAGE_MODEL_BASE_URL:}
      api-key: ${FAMILY_AGENT_PARSE_ORDER_IMAGE_MODEL_API_KEY:}
      model-name: ${FAMILY_AGENT_PARSE_ORDER_IMAGE_MODEL_NAME:}
      timeout-seconds: 60
      fallback-to-local-ocr: true
      max-image-bytes: 10485760
```

开启后，系统会先调用视觉模型提取图片文字；如果模型识别失败且 `fallback-to-local-ocr=true`，则回退到本地 OCR。视觉模型会接收订单截图图片，请确认截图中的收货地址、手机号、订单号、支付信息等隐私数据已脱敏，或你接受将图片发送给所配置模型服务的风险。

视觉模型只负责提取 `rawText`，后续候选样本解析、归一化预览和人工确认仍由后端规则完成。`parse_order_image` 仍只返回候选样本，不写入 `purchase_records`。本地 OCR 兜底只有在本地 OCR 已配置可用时才能成功。

项目提供 `scripts/local-ocr.py` 命令行脚本，基于 RapidOCR 在本机识别图片。需要识别真实图片时，先手动安装可选依赖：

```powershell
python -m pip install -r requirements-ocr.txt
```

直接测试脚本：

```powershell
python scripts/local-ocr.py --image data/inbox/screenshots/order-001.png
```

成功时 stdout 只输出识别文本，每个文本块一行。可以通过最小配置启用 Java 本地 OCR 适配器：

```yaml
family-agent:
  parse-order-image:
    local-ocr:
      enabled: true
```

默认会尝试执行：

```text
python scripts/local-ocr.py --image {imagePath}
```

也可以在启动后端时通过命令行启用：

```powershell
java -jar target/family-repurchase-agent.jar `
  --family-agent.parse-order-image.local-ocr.enabled=true
```

本地环境使用其他 OCR 命令时，可以覆盖完整配置：

```yaml
family-agent:
  parse-order-image:
    local-ocr:
      enabled: true
      executable: python
      arguments:
        - scripts/local-ocr.py
        - --image
        - "{imagePath}"
      timeout-seconds: 30
      charset: UTF-8
```

本地 OCR 命令需要把识别文本输出到 stdout。项目会读取 stdout 作为 OCR 原文，再交给 `OrderImageTextParser` 解析为候选样本；stderr 会作为 warning 或错误信息返回。

启动后可调用接口验证完整链路：

```powershell
curl.exe -X POST "http://127.0.0.1:8080/api/tools/parse-order-image" `
  -H "Content-Type: application/json" `
  -d "{\"imagePath\":\"data/inbox/screenshots/order-001.png\",\"owner\":\"jtxw\",\"platform\":\"pdd\",\"parseMode\":\"order_screenshot\",\"dryRun\":true}"
```

预期响应中 `rawText` 包含 OCR 原文、`candidateCount` 至少为 1，并包含只读边界 warning。OCR 只在本机运行，不会自动上传图片；识别效果取决于 RapidOCR、截图质量和页面布局。`parse_order_image` 仍只返回候选样本，不写入 `purchase_records`。

### 归一化复核

```powershell
curl -X POST "http://localhost:8080/api/tools/review-items/12/apply" `
  -H "Content-Type: application/json" `
  -d "{\"action\":\"confirm_normalization\",\"normalizedName\":\"沐浴露\",\"targetUnit\":\"L\",\"includeInBaseline\":true,\"note\":\"确认该商品归一化为沐浴露\"}"
```

### 查询归一化规则库

```powershell
curl -X GET "http://localhost:8080/api/tools/normalization-library"
```

### LLM 规则维护建议

```powershell
curl -X POST "http://localhost:8080/api/tools/normalization-rule-suggestions" `
  -H "Content-Type: application/json" `
  -d "{\"candidateMode\":\"legacy_fallback\",\"limit\":100,\"apply\":false}"
```

不传 `batchId` 和 `owner` 时，默认从全家庭候选样本分析规则建议；传入 `owner` 只会缩小候选订单来源，方便排障或局部分析。

### 查询归一化 LLM 任务

```powershell
curl -X GET "http://localhost:8080/api/tools/normalization-llm-tasks/1"
```

### 写入归一化规则库

页面“新增规则”填写归一化名称后，会自动建议小写英文规则编码，并以下划线分词（例如“橄榄油”对应 `olive_oil`）。手动修改编码后保留手填值，清空编码可恢复自动生成；更新已有规则时编码保持只读。重复编码会提示修改，不自动覆盖已有规则。

编码建议接口为 `POST /api/tools/normalization-rule-code-suggestion`，请求示例 `{"normalizedName":"橄榄油"}`，响应示例 `{"ruleCode":"olive_oil","exists":false}`。接口不保存规则；已有归一化名称沿用其编码，英文名称直接格式化，中文名称查询 Maven 依赖 `io.github.shenbinglife:offline-translate:1.0.0` 自带的中英词库，运行时不联网、不调用模型、不需要 API Key。为兼容 Java 17，仅使用该依赖的词库资源，不加载要求 Java 21 的翻译 API，也不引入其分词器。只匹配完整名称；词库未收录或译义不明确时提示手动填写，不逐字拼接或回退到拼音。例如“橄榄油”可生成 `olive_oil`；词库未覆盖所有商品名称，已有“猫粮”规则仍优先复用原编码。前端交互测试可执行 `node --test src/test/js/normalization-rule-code.test.cjs`。

```powershell
curl -X POST "http://localhost:8080/api/tools/normalization-library" `
  -H "Content-Type: application/json" `
  -d "{\"action\":\"add_keyword\",\"ruleCode\":\"cat_litter\",\"keyword\":\"豆腐猫砂\",\"matchType\":\"include\",\"priority\":90}"
```

`apply_rule_to_records` 默认扫描全家庭历史样本。`batchId` 和 `owner` 都是可选过滤条件；只有显式传入 `owner` 时才缩小回填范围。

### 手动 / 自然语言购买记录录入

```powershell
curl -X POST "http://localhost:8080/api/tools/record-purchase" `
  -H "Content-Type: application/json" `
  -d "{\"dryRun\":true,\"records\":[{\"productName\":\"猫砂\",\"price\":178.65,\"quantity\":20,\"unit\":\"kg\",\"platform\":\"jd\",\"purchaseDate\":\"2026-06-04 20:30:00\",\"sku\":\"2.5kg*8\",\"sourceText\":\"我在京东买了猫砂2.5kg*8，花了178.65元\"}]}"
```

### 判断当前价格

```powershell
curl -X POST "http://localhost:8080/api/tools/compare-price" `
  -H "Content-Type: application/json" `
  -d "{\"productName\":\"猫砂\",\"price\":89,\"quantity\":12,\"unit\":\"kg\"}"
```

### 查询历史价格基准线

```powershell
curl -X POST "http://localhost:8080/api/tools/compare-price" `
  -H "Content-Type: application/json" `
  -d "{\"productName\":\"纸巾\"}"
```

### 搜索原始购买记录
```powershell
curl -X POST "http://localhost:8080/api/tools/purchase-records/search" ` 
  -H "Content-Type: application/json" ` 
  -d "{\"keyword\":\"猫砂\",\"limit\":10}"
```

### 生成报告

```powershell
curl -X POST "http://localhost:8080/api/tools/generate-report" `
  -H "Content-Type: application/json" `
  -d "{\"month\":\"2026-05\"}"
```

---

## MCP / Agent 集成

应用启动后，支持 Streamable HTTP 的 MCP 客户端可连接 `http://127.0.0.1:8080/mcp`。连接配置与测试方式见 [MCP 客户端接入](docs/mcp-clients.md)。

当前 MCP tools：

| Tool | 作用 | 典型问题 |
|---|---|---|
| `import_file` | 导入本地 CSV / Excel 订单文件 | “导入 examples/sample_orders.csv” |
| `record_purchase` | 录入手动购买记录或自然语言抽取后的结构化购买记录 | “记录一下，我在京东买了猫砂2.5kg*8，花了178.65元” |
| `compare_price` | 不传 price / quantity / unit 时查询全家庭历史价格基准线；同时传入三者时返回与全家庭价格基准线的比较结果 | “猫砂历史最低价是多少？” / “猫砂 10.3 元 5kg 值得买吗？” |
| `search_purchase_records` | 按关键词检索原始购买记录；owner 仅是订单归属过滤条件，不生成价格基线 | “查一下我之前买过哪些猫砂” |
| `get_inventory` | 按完整归一化名称查询预计库存、剩余天数、耗尽日期与提醒日期 | “家里的猫砂还能用几天？” |
| `generate_report` | 生成指定月份的本地 Markdown 价格报告 | “生成 2026-05 的复购品报告” |

工具选择建议：

| 用户意图 | 推荐 MCP tool |
|---|---|
| 导入订单文件 | `import_file` |
| 记录一笔购买记录 / 从自然语言补充历史样本 | `record_purchase` |
| 判断当前价格是否值得买 | `compare_price` |
| 查询历史最低价 / 中位价 / 平均价 / 价格基准线 | `compare_price`（只传 productName） |
| 查询具体购买记录 / 排查历史样本来源 | `search_purchase_records` |
| 查询预计库存和补货时间 | `get_inventory`（传入 `normalizedName`） |
| 生成月度报告 | `generate_report` |

## 项目结构

```text
src/main/java/com/jtxw/familyagent/
├── application/        # 应用服务
├── domain/             # 领域模型与规则
├── infrastructure/     # SQLite、导入器、报告输出
└── interfaces/         # REST 与 MCP 协议入口

src/main/resources/static/repurchase-demo/  # 内置网页

docs/
├── mcp-clients.md      # MCP 客户端配置与调试
└── tool_contract.md    # MCP tools 契约说明

scripts/
├── inspect-mcp.ps1     # MCP Inspector 本地调试脚本
└── smoke-test-mcp.ps1  # MCP 握手与工具冒烟测试

assets/screenshots/     # Agent Host 调用 MCP tools 的示例截图
examples/               # 合成示例数据
```

适配器文档：

- [MCP 客户端接入](docs/mcp-clients.md)
- [Tool Contract](docs/tool_contract.md)

---

### Agent Host 示例

#### Claude Code
![Claude Code MCP Demo](/assets/screenshots/claude-code-mcp-compare-price.png)

#### CodeX
![CodeX MCP Demo](/assets/screenshots/codex-mcp-compare-price.png)

#### OpenClaw
![OpenClaw MCP Demo](/assets/screenshots/openclaw-mcp-compare-price.png)

---

## 隐私与安全

Family Repurchase Agent 默认本地运行。

- 数据默认保存在本机 SQLite
- 不登录电商平台
- 不读取 Cookie 或浏览器会话
- 不爬取购物网站
- 不自动下单
- 不上传真实订单数据到云端
- `examples/` 只使用合成示例数据

---

## 设计取舍

- Local-first：购买记录默认保存在本机，避免上传家庭消费数据。
- SQLite：项目面向单人 / 单家庭使用，SQLite 足以支撑本地历史样本查询。
- 内嵌 MCP Server 与 REST 共用应用服务，库存和价格规则集中在业务层维护。
- 工具计算优先：LLM 负责理解意图和解释结果，价格判断由后端基于历史样本计算。
- 价格判断阈值当前采用可配置的启发式 MVP 规则：当前单价低于历史最低价，或低于历史中位价一定比例时判断为好价；明显高于历史中位价时判断为偏贵。具体阈值和工具返回契约见 [Tool Contract](docs/tool_contract.md)。
- 自然语言录入：用于补足京东、拼多多、线下超市等不方便导出订单的平台。LLM 只负责从自然语言中抽取结构化字段，后端负责最终校验和入库决策。
- 归一化规则闭环：系统不会让未确认的低置信归一化结果直接进入价格基准。人工复核用于修正购买记录；长期知识通过 `normalization_rules` 和 `normalization_rule_keywords` 维护，避免规则膨胀和样本污染。
- LLM 辅助规则维护而非自动入库：LLM 只负责从历史购买记录中发现规则库缺口，并建议新增规则或 include / exclude keyword。是否写入规则库由 `apply` 控制，写入前仍经过本地校验和 `NormalizationLibraryService`。
- 后端确定性收敛标准品类与单位：LLM 可以辅助理解复杂商品标题，但最终 normalizedName 和 targetUnit 仍由后端规则收敛。这样可以避免同类商品被拆成多个价格基准，也避免把规格值或不稳定包装单位误当成统计单位。
---

## License

This project is licensed under the Apache License 2.0.

This repository is intended for learning, portfolio demonstration, and technical discussion.
Demo data is synthetic or anonymized. Do not commit real personal consumption records,
real order exports, credentials, tokens, SSH keys, or production configuration files.
