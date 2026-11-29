# MCP 工具契约

应用通过 `/mcp` 提供 Streamable HTTP 工具。客户端可用 `tools/list` 获取当前输入和输出 Schema。下表列出的 REST 接口与 MCP 调用共用应用服务。连接和调试方式见 [MCP 客户端接入](mcp-clients.md)。

| 工具 | 用途 | 对应 REST |
| --- | --- | --- |
| `import_file` | 导入服务器上的订单文件 | `POST /api/tools/import-file` |
| `record_purchase` | 预览或保存结构化购买记录 | `POST /api/tools/record-purchase` |
| `compare_price` | 查询价格基准或比较当前报价 | `POST /api/tools/compare-price` |
| `search_purchase_records` | 检索原始购买记录 | `POST /api/tools/purchase-records/search` |
| `get_inventory` | 查询指定商品的预计库存 | `POST /api/inventory/lookup` |
| `generate_report` | 写入月度 Markdown 报告 | `POST /api/tools/generate-report` |

## 通用约定

成功时 `isError=false`，`structuredContent` 包含结构化结果，`content` 同时提供该结果的 JSON 文本。客户端优先读取 `structuredContent`。业务失败时 `isError=true`，错误说明在 `content` 中。错误文案可能变化，当前没有可供程序分支使用的稳定业务错误码。

`owner` 表示订单归属人，用于溯源和辅助查重。`search_purchase_records` 可按归属人过滤。`compare_price` 使用全家庭的有效历史样本。

## `import_file`

`filePath` 为必填字符串，指向运行应用的主机上的 `.csv`、`.xlsx` 或 `.xls` 普通文件。相对路径以服务端工作目录为起点。校验以文件解析后的真实路径为准。默认允许 `examples`、`data/imports` 和 `imports`，可用 `FAMILY_AGENT_IMPORT_ALLOWED_DIRS` 覆盖。`owner` 可省略，提供时须为非空字符串。

```json
{"filePath":"examples/sample_orders.csv","owner":"demo"}
```

| 返回字段 | 含义 |
| --- | --- |
| `batchId` | 导入批次 ID |
| `totalCount` | 文件中解析到的记录数 |
| `importedCount` | 写入购买记录的数量 |
| `reviewCount` | 新建的待复核项数量 |
| `message` | 导入结果说明 |

路径不存在、越出允许目录或文件格式不受支持时返回工具错误。调用成功后请展示导入和复核数量，必要时引导用户查看该批次。

## `record_purchase`

录入已整理的购买信息。`dryRun` 为必填布尔值，`records` 为必填的非空数组。`dryRun=true` 只返回归一化和复核预览，`dryRun=false` 保存购买记录和复核项。实际保存时会再次校验，并检查历史库中的疑似重复。该工具只处理购买记录，库存同步是独立操作。

### `records[]` 输入

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `productName` | string | 是 | 原始商品名称，不能为空 |
| `price` | number | 是 | 本条记录的购买总价，人民币，须大于 0 |
| `quantity` | number | 是 | 与总价对应的数量，须大于 0 |
| `unit` | string | 是 | 数量单位，不能为空 |
| `normalizedName` | string | 否 | 用户明确提供的归一化名称。省略时由后端匹配规则 |
| `platform` | string | 否 | 购买平台，默认 `manual` |
| `purchaseDate` | string | 否 | `yyyy-MM-dd` 或 `yyyy-MM-dd HH:mm:ss`。省略时使用服务端当天 |
| `owner` | string | 否 | 订单归属人，默认 `jtxw` |
| `shopName`、`sku`、`note`、`sourceText` | string | 否 | 店铺、规格、备注、自然语言原文 |
| `confirmOutOfRange` | boolean | 否 | 用户已确认接受超出历史价格区间的样本，默认 `false`。其他复核规则仍生效 |

```json
{
  "dryRun": true,
  "records": [
    {"productName":"膨润土猫砂","price":89,"quantity":12,"unit":"kg","purchaseDate":"2026-05-04"}
  ]
}
```

### `structuredContent`

| 字段 | 含义 |
| --- | --- |
| `dryRun` | 本次是否为预览 |
| `savedCount` | 实际写入的购买记录数，预览时为 0 |
| `reviewCount` | 预览时为预计生成的复核项数，保存时为实际生成数。同一记录可能有多项原因 |
| `records` | 按输入顺序返回每条记录的处理结果 |

每条结果包含 `recordId`（预览时为 `null`）、`productName`、`normalizedName`、`price`、处理后的 `quantity` 和 `unit`、`unitPrice`、`decision`、`reviewRequired` 和 `reviewReasons`。`decision` 为 `include` 或 `exclude`，表示是否纳入价格统计。保存成功也可能返回 `exclude`，例如疑似重复或单位无法可靠换算的记录。

Agent Host 应先用预览展示商品、数量、单位和复核原因，等用户确认后再提交保存请求。回答保存结果时，以实际返回的记录数和复核数为准。

## `compare_price`

`productName` 必填。只传商品名称时查询历史基准，返回 `mode=baseline_only`。同时传入人民币总价 `price`、总数量 `quantity` 和 `unit` 时比较报价，返回 `mode=compare`。三个报价字段必须同时提供或同时省略，价格和数量须为正数，单位须为非空字符串。

```json
{"productName":"猫砂"}
```

```json
{"productName":"膨润土猫砂","price":49.9,"quantity":10,"unit":"kg"}
```

历史样本按归一化商品名称和相同计量单位筛选，只使用已纳入统计、未重复且总金额大于 0 的人民币记录。历史记录的币种未填写时按人民币处理。基准查询使用商品规则的标准单位，无法确定标准单位时返回工具错误。报价比较使用请求提供的单位，`kg` 与 `g` 等不同单位会分别统计。结果是同归一化商品的参考价，品牌、材质和 SKU 的可比性需结合实际商品核对。

### `structuredContent`

| 字段 | 含义和子字段 |
| --- | --- |
| `mode` | `baseline_only` 或 `compare` |
| `productName`、`normalizedName` | 请求的商品名和归一化名称 |
| `current` | `price`、`quantity`、`unit`、`unitPrice` 和计算公式 `formula`。基准查询时为 `null` |
| `baseline` | `sampleSize`、`unit`、`historicalMin`、`historicalMedian`、`historicalAverage`、`dateRange`（`from`、`to`）。没有可比记录时，样本数为 0，价格和日期范围为 `null` |
| `decision` | `code`、`text`、`reason`、`confidence`。基准查询时为 `null` |
| `evidence` | `source` 为 `local_purchase_history`。`sourceRecords` 提供代表性样本，`excludedRecordCount` 和 `excludedReasons` 描述因单位不同而排除的候选样本，`outliers` 列出高价异常样本 |
| `warnings` | 文本数组，可提示样本偏少、单位不同、均价明显高于中位价或暂无可比样本 |

`evidence.sourceRecords` 和 `outliers` 中的条目包含 `recordId`、`role`、`purchaseDate`、`productName`、`price`、`quantity`、`unit`、`unitPrice`、`unitPriceUnit`、`originalQuantity`、`originalUnit` 和 `owner`。`role` 有 `historical_min`、`median_sample`、`latest` 和 `high_outlier`。代表性样本只覆盖历史记录的一部分。

### 决策规则

| `decision.code` | 触发条件 |
| --- | --- |
| `insufficient_data` | 没有同口径的历史样本 |
| `good_price` | 当前单价不高于历史最低价，或不高于历史中位价的 92% |
| `expensive` | 未命中好价条件，且当前单价达到或超过历史中位价的 112% |
| `normal_price` | 有历史样本，且未命中其他条件 |

阈值可由 `family-agent.price-decision.good-price-median-factor` 和 `family-agent.price-decision.expensive-price-median-factor` 覆盖。少于 3 条可比样本时 `confidence=low`，其余为 `medium`。

回答报价时引用当前单价、历史最低价和中位价、样本数、结论及相关 `warnings`。只问历史价格时，给出统计单位、日期范围、样本数和所需的历史价格。工具提示数据不足时按原意转述。

## `search_purchase_records`

按关键词只读检索原始订单样本，可用来核对店铺、规格和购买日期。结果可能包含未纳入价格统计的记录。查正式价格基准请调用 `compare_price`。

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `keyword` | string | 是 | 非空关键词，匹配商品名、SKU、分类或归一化名称 |
| `productKeyword` | string 或 null | 否 | 商品关键词，匹配商品名、归一化名称或分类。与主关键词须命中同一条记录 |
| `owner` | string 或 null | 否 | 订单归属人筛选，省略或空白时查询全家庭 |
| `limit` | integer | 否 | 正整数，默认 20，大于 50 时按 50 处理 |
| `fromDate`、`toDate` | string 或 null | 否 | 日期格式 `yyyy-MM-dd`，包含起止两天。开始日期不能晚于结束日期 |

```json
{"keyword":"鲜朗","productKeyword":"猫粮","limit":5,"fromDate":"2026-01-01","toDate":"2026-11-22"}
```

| 返回字段 | 含义 |
| --- | --- |
| `keyword` | 去除首尾空白后的主关键词 |
| `scope`、`owner` | `FAMILY` 表示全家庭且 `owner=null`，`OWNER` 表示按归属人过滤 |
| `matchedCount` | 符合全部筛选条件的记录总数，独立于 `limit` |
| `returnedCount` | 本次返回的记录数 |
| `records` | 按订单时间倒序返回的记录，无匹配时为空数组 |
| `warnings` | 原始记录和价格统计口径的差异提示 |

每条记录包含 `recordId`、`orderTime`、`platform`、`owner`、`productName`、`sku`、`category`、`subCategory`、`quantity`、`unit`、`totalAmount`、`currency`、`normalizedName`、`unitPrice` 和 `shopName`。除 `productName` 外，这些明细字段可为 `null`。回答「买过几次」时使用 `matchedCount`，引用具体商品时以实际返回的记录为准。

## `get_inventory`

传入规则库中的完整归一化名称 `normalizedName`，例如 `{"normalizedName":"猫砂"}`。工具去除首尾空白后按名称匹配，未知名称会返回工具错误。此查询不会更新库存、预测缓存或消耗速度。

| 返回字段 | 含义 |
| --- | --- |
| `normalizedName`、`tracked` | 归一化名称及是否已建立库存档案 |
| `estimatedQuantity`、`unit` | 今日预计库存及其单位。数量为 `null` 表示未知，0 表示库存为零 |
| `remainingDays` | 剩余完整自然日数，未知时为 `null` |
| `depletionDate`、`reminderDate` | 预计耗尽日期和原计划提醒日期，采用上海自然日，格式为 `yyyy-MM-dd` |
| `status`、`estimateSource`、`estimatePending` | 当前状态、消耗估算来源（`AUTO`、`MANUAL` 或 `null`）及是否等待可靠消耗速度 |
| `snoozedUntil` | 提醒延后日期，未设置时为 `null`。是否处于延后状态以 `status` 为准 |

规则存在但尚未建档时，`tracked=false`，数量和日期为 `null`。回答时保留单位、估算状态和延后信息。

## `generate_report`

传入必填字符串 `month`，格式为 `yyyy-MM`，月份须为 01 至 12。例如 `{"month":"2026-05"}`。默认写入服务端工作目录下的 `reports/<month>.md`，可通过 `family-agent.reports-dir` 修改目录。该月无可统计记录时也会生成报告。

| 返回字段 | 含义 |
| --- | --- |
| `month` | 报告月份 |
| `recordCount` | 纳入该月报告的购买记录数 |
| `totalAmount` | 纳入该月报告的金额合计 |
| `pendingReviewCount` | 当前全库待复核项数 |
| `reportPath` | 服务端上的 Markdown 文件路径 |
| `message` | 报告生成结果说明 |

回答时可展示月份、记录数、金额、待复核数和报告路径。完整报告正文保存在服务端文件中。
