# 提示词维护

直接编辑对应的 UTF-8 文件。修改后运行 `mvn package`，重启服务。网页预设更新后需刷新页面。刷新会清空当前预览和分批分析缓存，请先处理未保存的订单。

| 场景 | 文件 | 使用方式 |
| --- | --- | --- |
| 首页文字聊天 | [系统指令](assistant-chat/v1/system.md) · [周末补充](assistant-chat/v1/weekend.md) | 使用上海日期 `{{today}}`。只有问到周末才追加含 `{{endOfWeekend}}` 的说明 |
| 聊天上传截图 | [系统指令](assistant-screenshot/v1/system.md) · [默认问题](assistant-screenshot/v1/user.md) | 使用 `{{today}}`。用户没有附言时才用默认问题 |
| 订单导入 AI 商品规则助手 | [系统指令](import-rules/v2/system.md) · [每批输入](import-rules/v2/user.md) | `{{inputJson}}` 包含本批商品、已有规则和分析要求。模型先给简述，再给建议 JSON |
| 归一化规则建议 | [系统指令](normalization-rule-suggestion/v1/system.md) · [用户模板](normalization-rule-suggestion/v1/user.md) | `{{inputJson}}` 为归一化候选数据 |
| 订单截图文字提取 | [系统指令](parse-order-image/v1/system.md) · [提取任务](parse-order-image/v1/user.md) | 仅用于 OCR，保留原文和警告字段 |
| MCP 工具 | [工具说明](mcp-tools/v1/) | 每个文件对应一个同名工具。参数、返回值结构和执行权限由代码管理 |
| 网页公开预设 | [presets.json](public/v1/presets.json) | `starters` 是首页快捷提问。`importModes` 定义智能、仅已复购、全面和自定义分析的提示词。填写分析要求时，网页把用户输入追加到相应提示词后 |

## 修改约定

- 保留表中的占位符。只对模板做一次替换，用户输入不会作为模板再次解析。不要把 JSON 示例中的普通花括号改成双花括号。
- 保持响应字段、单位和输出顺序与解析器一致。导入助手的每批输入默认为纯 JSON。
- 网页接口 `GET /api/assistant/prompt-presets` 只提供公开预设文件。请勿在其中放入服务端指令、真实订单或密钥。
- 服务端从 classpath 读取并缓存模板，缺失、空白或占位符不符合约定会报错。新增版本时，在 [PromptTemplate.java](../../java/com/jtxw/familyagent/infrastructure/llm/PromptTemplate.java) 切换相应路径，新增公开预设版本时同步调整 AssistantController 的固定路径。
