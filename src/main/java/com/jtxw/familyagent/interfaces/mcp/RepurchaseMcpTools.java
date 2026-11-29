package com.jtxw.familyagent.interfaces.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jtxw.familyagent.application.ImportApplicationService;
import com.jtxw.familyagent.application.InventoryApplicationService;
import com.jtxw.familyagent.application.PriceAnalysisApplicationService;
import com.jtxw.familyagent.application.PurchaseRecordSearchService;
import com.jtxw.familyagent.application.RecordPurchaseApplicationService;
import com.jtxw.familyagent.application.ReportApplicationService;
import com.jtxw.familyagent.interfaces.rest.request.ComparePriceRequest;
import com.jtxw.familyagent.interfaces.rest.request.GenerateReportRequest;
import com.jtxw.familyagent.interfaces.rest.request.ImportFileRequest;
import com.jtxw.familyagent.interfaces.rest.request.RecordPurchaseRequest;
import com.jtxw.familyagent.interfaces.rest.request.SearchPurchaseRecordsRequest;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.validation.Validator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.File;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 17:32:01
 * @Description: Spring Boot 内嵌 MCP 协议适配器，负责注册工具、校验参数并调用同进程的复购应用服务
 */
@Configuration(proxyBeanMethods = false)
public class RepurchaseMcpTools {
    /** 未指定目录配置时允许导入的本地目录，均相对于应用工作目录。 */
    private static final List<String> DEFAULT_IMPORT_DIRS = List.of("examples", "data/imports", "imports");

    /** 与 REST 共用的 JSON 序列化配置，非空。 */
    private final ObjectMapper objectMapper;
    /** 应用请求参数校验器，非空。 */
    private final Validator validator;
    /** 限制 MCP 导入路径的文件校验器，非空。 */
    private final ImportFilePathValidator importFilePathValidator;
    /** 订单导入用例，非空。 */
    private final ImportApplicationService importService;
    /** 手动记录购买用例，非空。 */
    private final RecordPurchaseApplicationService purchaseService;
    /** 价格判断用例，非空。 */
    private final PriceAnalysisApplicationService priceService;
    /** 原始购买记录检索用例，非空。 */
    private final PurchaseRecordSearchService searchService;
    /** 库存与提醒查询用例，非空。 */
    private final InventoryApplicationService inventoryService;
    /** 报告生成用例，非空。 */
    private final ReportApplicationService reportService;

    /**
     * 创建 MCP 工具适配器，注册依赖均由主应用注入。
     *
     * @param objectMapper 主应用 JSON 转换器
     * @param validator 请求参数校验器
     * @param importAllowedDirs 可导入目录，使用平台路径分隔符，留空时使用默认目录
     * @param importService 订单导入用例
     * @param purchaseService 手动购买记录用例
     * @param priceService 价格比较用例
     * @param searchService 原始购买记录检索用例
     * @param inventoryService 库存查询用例
     * @param reportService 报告生成用例
     */
    public RepurchaseMcpTools(ObjectMapper objectMapper, Validator validator,
                             @Value("${family-agent.mcp.import-allowed-dirs:}") String importAllowedDirs,
                             ImportApplicationService importService, RecordPurchaseApplicationService purchaseService,
                             PriceAnalysisApplicationService priceService, PurchaseRecordSearchService searchService,
                             InventoryApplicationService inventoryService, ReportApplicationService reportService) {
        this.objectMapper = objectMapper;
        this.validator = validator;
        List<String> allowedDirs = importAllowedDirs.isBlank() ? DEFAULT_IMPORT_DIRS
                : Arrays.stream(importAllowedDirs.split(File.pathSeparator)).map(String::trim)
                        .filter(directory -> !directory.isBlank()).toList();
        this.importFilePathValidator = new ImportFilePathValidator(allowedDirs.stream().map(Path::of)
                .map(path -> path.toAbsolutePath().normalize()).toList());
        this.importService = importService;
        this.purchaseService = purchaseService;
        this.priceService = priceService;
        this.searchService = searchService;
        this.inventoryService = inventoryService;
        this.reportService = reportService;
    }

    /**
     * 将项目的六个工具注册到 Spring AI Streamable HTTP Server。
     *
     * @return MCP 同步工具定义列表
     */
    @Bean
    public List<McpServerFeatures.SyncToolSpecification> repurchaseToolSpecifications() {
        return List.of(importFileTool(), recordPurchaseTool(), comparePriceTool(), searchPurchaseRecordsTool(),
                getInventoryTool(), generateReportTool());
    }

    /**
     * 复用 REST 入口的参数约束，转换完毕后由工具方法调用应用服务。
     *
     * @param arguments 按工具 Schema 清洗的输入字段
     * @param requestType 共用的接口请求类型
     * @param <T> 请求泛型
     * @return 校验通过的请求对象
     * @throws ToolExecutionException 参数不满足接口约束时抛出
     */
    private <T> T validatedRequest(Map<String, Object> arguments, Class<T> requestType) {
        T request = objectMapper.convertValue(arguments, requestType);
        var violations = validator.validate(request);
        if (!violations.isEmpty()) {
            String message = violations.stream()
                    .map(violation -> violation.getPropertyPath() + " " + violation.getMessage())
                    .sorted().findFirst().orElseThrow();
            throw new ToolExecutionException(message);
        }
        return request;
    }

    /**
     * 构建与现有工具契约一致的输入对象 Schema。
     *
     * @param properties 允许的字段定义
     * @param required 必填字段名称
     * @return MCP SDK 使用的输入 Schema，禁止额外属性
     */
    private static McpSchema.JsonSchema inputSchema(Map<String, Object> properties, List<String> required) {
        return new McpSchema.JsonSchema("object", properties, required, false, null, null);
    }

    /**
     * 定义本地订单文件导入 MCP tool。
     *
     * <p>该工具只接收已配置安全目录下的 CSV 或 Excel 文件路径。
     * 导入应用服务负责表头识别、金额分摊、商品归一化、规格解析、去重和待复核项生成。</p>
     *
     * <p>该工具不访问电商网站、浏览器 Cookie 或外部账号。</p>
     *
     * @return import_file tool specification
     */
    McpServerFeatures.SyncToolSpecification importFileTool() {
        return new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder().name("import_file")
                        .title("Import Order File")
                        .description("""
                                导入本地订单文件，适合处理淘宝 / 京东 / 拼多多等平台导出的 CSV 或 Excel 历史订单。
                                工具只接受已配置安全目录下的文件路径；后端会完成表头识别、金额分摊、商品归一化、规格解析、去重和待复核项生成。
                                owner 表示订单归属人，用于溯源和重复检测辅助，不参与价格基准隔离。
                                适用于批量沉淀历史样本，不适用于实时访问电商账号或读取浏览器数据。
                                """)
                        .annotations(toolAnnotations("Import Order File", false, false, false))
                        .inputSchema(inputSchema(
                                properties(
                                        property("filePath", stringSchema("本地 CSV 或 Excel 文件路径")),
                                        property("owner", stringSchema("订单归属人，可选，用于溯源和重复检测辅助"))
                                ),
                                List.of("filePath")
                        ))
                        .outputSchema(objectSchema(properties(
                                property("batchId", numberSchema("导入批次 ID")),
                                property("totalCount", numberSchema("文件总记录数")),
                                property("importedCount", numberSchema("成功导入记录数")),
                                property("reviewCount", numberSchema("待复核记录数")),
                                property("message", stringSchema("导入结果说明"))
                        )))
                        .build(),
                null,
                this::handleImportFile
        );
    }

    /**
     * 定义结构化购买记录录入 MCP tool。
     *
     * <p>该工具用于接收已经由用户、LLM 或截图解析流程整理好的购买样本，
     * 并委托购买记录应用服务完成业务校验、商品归一化、重复检测、入库和复核项生成。</p>
     *
     * <p>调用方只负责提供商品名、价格、数量、单位等结构化字段；是否纳入价格基准、是否需要人工复核由后端确定性规则判断。</p>
     *
     * @return record_purchase tool specification
     */
    McpServerFeatures.SyncToolSpecification recordPurchaseTool() {
        String title = "Record Purchase";
        return new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder().name("record_purchase")
                        .title(title)
                        .description("""
                                录入已经结构化的购买样本，适合把用户手动确认的购买记录、截图解析结果或自然语言整理结果写入全家庭样本库。
                                owner 表示订单归属人，用于溯源和重复检测辅助，不参与价格基准隔离。
                                调用方只负责提供商品名、价格、数量、单位等字段；是否纳入价格基准、是否需要复核、是否疑似重复，均由后端规则判断。
                                dryRun=true 时仅预览校验和归一化结果，dryRun=false 时才写入 purchase_records。
                                """)
                        .annotations(toolAnnotations(title, false, false, false))
                        .inputSchema(inputSchema(
                                properties(
                                        property("dryRun", booleanSchema("是否只预览不写入数据库")),
                                        property("records", arraySchema(recordPurchaseInputSchema()))
                                ),
                                List.of("dryRun", "records")
                        ))
                        .outputSchema(objectSchema(properties(
                                property("dryRun", booleanSchema("是否只预览不写入数据库")),
                                property("savedCount", numberSchema("实际写入 purchase_records 的记录数")),
                                property("reviewCount", numberSchema("生成的复核项数量")),
                                property("records", arraySchema(recordPurchaseOutputSchema()))
                        )))
                        .build(),
                null,
                this::handleRecordPurchase
        );
    }

    /**
     * 定义原始购买记录关键词检索 MCP tool。
     *
     * <p>该工具调用同进程内的只读购买记录应用服务，返回原始订单样本，不生成价格基线。</p>
     *
     * @return search_purchase_records tool specification
     */
    McpServerFeatures.SyncToolSpecification searchPurchaseRecordsTool() {
        String title = "Search Purchase Records";
        return new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder().name("search_purchase_records")
                        .title(title)
                        .description("""
                                按关键词检索原始历史购买记录，用于排查 compare_price 无可靠基线、商品归一化遗漏、历史样本来源或订单明细。
                                该工具返回的是原始订单样本，不会生成标准价格基线，也不能直接替代 compare_price 的价格判断。
                                owner 只是订单归属过滤条件；不传、空字符串或 null 时检索全家庭原始记录。
                                按品牌与商品组合检索时拆成 keyword 和 productKeyword，例如“鲜朗猫粮”传“鲜朗”和“猫粮”。统计购买记录数使用 matchedCount。
                                使用本工具回答时，应明确说明结果来自原始记录检索，可靠性低于已归一化的价格基线。
                                """)
                        .annotations(toolAnnotations(title, true, false, true))
                        .inputSchema(inputSchema(
                                properties(
                                        property("keyword", stringSchema("查询关键词，例如 猫砂；按原始商品名、SKU、分类和归一化名称检索")),
                                        property("productKeyword", nullableStringSchema("可选商品词，与 keyword 同时匹配，例如 keyword=鲜朗 时传猫粮")),
                                        property("owner", nullableStringSchema("订单归属人过滤条件，可选；不传、空字符串或 null 时检索全家庭原始记录")),
                                        property("limit", integerSchema("可选返回条数；后端默认 20，最大 50")),
                                        property("fromDate", nullableStringSchema("可选开始日期，格式 yyyy-MM-dd")),
                                        property("toDate", nullableStringSchema("可选结束日期，格式 yyyy-MM-dd"))
                                ),
                                List.of("keyword")
                        ))
                        .outputSchema(objectSchema(properties(
                                property("keyword", stringSchema("清洗后的查询关键词")),
                                property("scope", stringSchema("原始记录检索范围，FAMILY 表示全家庭原始记录，OWNER 表示指定订单归属人的原始记录")),
                                property("owner", nullableStringSchema("指定订单归属人过滤条件；全家庭查询时为空")),
                                property("matchedCount", numberSchema("符合查询条件的原始记录总数")),
                                property("returnedCount", numberSchema("实际返回的记录数量")),
                                property("records", arraySchema(searchPurchaseRecordItemOutputSchema())),
                                property("warnings", arraySchema(stringSchema("风险提示，说明结果不是价格基线")))
                        )))
                        .build(),
                null,
                this::handleSearchPurchaseRecords
        );
    }

    /**
     * 注册按归一化名称查询家庭库存的纯查询 MCP 工具。
     *
     * @return 符合后端查询结构的 get_inventory 工具定义
     */
    McpServerFeatures.SyncToolSpecification getInventoryTool() {
        String title = "Get Product Inventory";
        return new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder().name("get_inventory")
                        .title(title)
                        .description("""
                                按规则库中的完整归一化名称查询一个商品的预计库存、剩余完整天数、耗尽日期和提醒日期。
                                例如查询猫砂，用 normalizedName=猫砂。名称不明确时向用户确认。
                                tracked=false 表示尚未建立库存档案；空值表示未知或不可估算，只有明确返回 0 才表示库存为零。
                                回复时保留单位、库存状态和延后提醒信息。日期采用上海自然日，只查询，不修改库存。
                                """)
                        .annotations(toolAnnotations(title, true, false, true))
                        .inputSchema(inputSchema(properties(
                                property("normalizedName", stringSchema("规则库中的完整归一化商品名称，例如 猫砂"))
                        ), List.of("normalizedName")))
                        .outputSchema(objectSchema(properties(
                                property("normalizedName", stringSchema("归一化商品名称")),
                                property("tracked", Map.of("type", "boolean", "description", "是否已建立库存档案")),
                                property("estimatedQuantity", nullableNumberSchema("预计今日库存，单位由 unit 指定；未知时为空")),
                                property("unit", nullableStringSchema("库存数量的计量单位")),
                                property("remainingDays", nullableNumberSchema("剩余完整自然日数；未知时为空")),
                                property("depletionDate", nullableStringSchema("预计耗尽日期，yyyy-MM-dd；未知时为空")),
                                property("reminderDate", nullableStringSchema("原计划提醒日期，yyyy-MM-dd；未知时为空")),
                                property("status", stringSchema("库存或补货状态")),
                                property("estimateSource", nullableStringSchema("所选消耗来源，AUTO 自动估算，MANUAL 用户自定义")),
                                property("estimatePending", Map.of("type", "boolean", "description", "是否等待可用的消耗速度")),
                                property("snoozedUntil", nullableStringSchema("提醒延后至的日期，yyyy-MM-dd；未设置时为空"))
                        )))
                        .build(),
                null,
                this::handleGetInventory
        );
    }

    /**
     * 定义家庭复购品价格分析 MCP tool。
     *
     * <p>该工具是价格分析主入口，统一承载历史价格基线查询和当前价格比较两种模式。
     * 只传 productName 时返回 baseline_only 结果；同时传入 price、quantity、unit 时返回 compare 结果。</p>
     * <p>价格基线和判断结论均由 Spring Boot 后端基于本地历史样本和确定性规则生成；
     * MCP Server 只负责参数校验、调用应用服务和返回结构化结果。</p>
     *
     * @return compare_price tool specification
     */
    McpServerFeatures.SyncToolSpecification comparePriceTool() {
        return new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder().name("compare_price")
                        .title("Compare Product Price")
                        .description("""
                                家庭复购品价格分析主工具。
                                只传 productName 时，返回该商品的全家庭历史价格基线，包括样本数、历史最低价、中位数、均价和代表性历史记录。
                                同时传入 price、quantity、unit 时，会先计算当前单位价格，再与全家庭历史价格基线比较，输出好价、正常价格、偏贵或数据不足等判断。
                                价格基线按归一化商品名称和相同计量单位统计，是同归一化商品参考价；品牌、材质和 SKU 的可比性需另行核对。
                                price、quantity、unit 必须同时提供或同时省略；默认价格基准、比价分析和规则维护均使用全家庭样本。
                                """)
                        .annotations(toolAnnotations("Compare Product Price", true, false, true))
                        .inputSchema(inputSchema(
                                properties(
                                        property("productName", stringSchema("商品名称")),
                                        property("price", numberSchema("当前总价或实付金额")),
                                        property("quantity", numberSchema("当前数量")),
                                        property("unit", stringSchema("计量单位"))
                                ),
                                List.of("productName")
                        ))
                        .outputSchema(objectSchema(properties(
                                property("mode", stringSchema("响应模式：baseline_only 或 compare")),
                                property("productName", stringSchema("原始商品名称")),
                                property("normalizedName", stringSchema("标准化商品名称")),
                                property("current", nullableObjectSchema(properties(
                                        property("price", numberSchema("当前总价")),
                                        property("quantity", numberSchema("当前数量")),
                                        property("unit", stringSchema("计量单位")),
                                        property("unitPrice", numberSchema("当前单位价格")),
                                        property("formula", stringSchema("单位价格计算表达式"))
                                ))),
                                property("baseline", objectSchema(properties(
                                        property("sampleSize", numberSchema("历史样本数量")),
                                        property("unit", stringSchema("历史统计统一单位")),
                                        property("historicalMin", nullableNumberSchema("历史最低单位价格")),
                                        property("historicalMedian", nullableNumberSchema("历史中位数单位价格")),
                                        property("historicalAverage", nullableNumberSchema("历史平均单位价格")),
                                        property("dateRange", nullableObjectSchema(properties(
                                                property("from", stringSchema("历史样本最早购买日期")),
                                                property("to", stringSchema("历史样本最晚购买日期"))
                                        )))
                                ))),
                                property("decision", nullableObjectSchema(properties(
                                        property("code", stringSchema("价格判断编码")),
                                        property("text", stringSchema("价格判断展示文本")),
                                        property("reason", stringSchema("判断原因")),
                                        property("confidence", stringSchema("判断置信度"))
                                ))),
                                property("evidence", objectSchema(properties(
                                        property("source", stringSchema("证据来源")),
                                        property("sourceRecords", arraySchema(sourceRecordOutputSchema())),
                                        property("excludedRecordCount", numberSchema("被排除记录数量")),
                                        property("excludedReasons", arraySchema(stringSchema("排除原因"))),
                                        property("outliers", arraySchema(sourceRecordOutputSchema()))
                                ))),
                                property("warnings", arraySchema(stringSchema("风险提示")))
                        )))
                        .build(),
                null,
                this::handleComparePrice
        );
    }

    /**
     * 定义生成价格报告的 MCP tool，并保持 outputSchema 与后端 REST 返回字段一致。
     *
     * <p>该 schema 需要包含 message，否则 MCP Host 会因 structuredContent 额外字段校验失败。</p>
     *
     * @return generate_report tool specification
     */
    McpServerFeatures.SyncToolSpecification generateReportTool() {
        return new McpServerFeatures.SyncToolSpecification(
                McpSchema.Tool.builder().name("generate_report")
                        .title("Generate Repurchase Price Report")
                        .description("""
                                生成指定月份的家庭复购品价格报告，汇总本地样本库中已纳入统计的购买记录、金额、待复核数量和价格分析结果。
                                适合做阶段性复盘和留档，不用于实时比价；实时购买决策应优先使用 compare_price。
                                """)
                        .annotations(toolAnnotations("Generate Repurchase Price Report", false, false, true))
                        .inputSchema(inputSchema(
                                properties(property("month", stringSchema("报告月份，格式为 yyyy-MM"))),
                                List.of("month")
                        ))
                        .outputSchema(objectSchema(properties(
                                property("month", stringSchema("报告月份")),
                                property("recordCount", numberSchema("纳入报告的记录数")),
                                property("totalAmount", numberSchema("纳入统计的金额合计")),
                                property("pendingReviewCount", numberSchema("待复核记录数")),
                                property("reportPath", stringSchema("生成的报告文件路径")),
                                property("message", stringSchema("报告生成结果说明"))
                        )))
                        .build(),
                null,
                this::handleGenerateReport
        );
    }

    /**
     * 校验本地文件路径并执行导入，成功导入将写入购买记录。
     *
     * @param exchange MCP 同步交换上下文
     * @param request 文件路径和可选订单归属
     * @return 导入批次摘要或校验错误
     */
    private McpSchema.CallToolResult handleImportFile(McpSyncServerExchange exchange, McpSchema.CallToolRequest request) {
        try {
            Map<String, Object> args = arguments(request);
            ImportFilePathValidator.SafeImportFile safeFile = importFilePathValidator.validate(requireString(args, "filePath"));

            // 将校验后的真实路径交给同进程的导入服务，沿用服务器目录白名单
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("filePath", safeFile.resolvedPath().toString());
            String owner = optionalString(args, "owner");
            if (owner != null) {
                body.put("owner", owner);
            }
            return toolSuccess(importService.importFile(validatedRequest(body, ImportFileRequest.class).toCommand()));
        } catch (Exception e) {
            return toolError(e);
        }
    }

    /**
     * 查询价格基线或比较当前报价，报价三项参数需要同时提供。
     *
     * @param exchange MCP 同步交换上下文
     * @param request 商品名称和可选报价参数
     * @return 价格基线、比价结果或校验错误
     */
    private McpSchema.CallToolResult handleComparePrice(McpSyncServerExchange exchange, McpSchema.CallToolRequest request) {
        try {
            Map<String, Object> args = arguments(request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("productName", requireString(args, "productName"));
            boolean hasPrice = args.containsKey("price");
            boolean hasQuantity = args.containsKey("quantity");
            boolean hasUnit = args.containsKey("unit");
            if (!(hasPrice == hasQuantity && hasPrice == hasUnit)) {
                throw new ToolExecutionException("price、quantity、unit 必须同时提供，或同时省略。");
            }
            if (hasPrice) {
                body.put("price", requirePositiveNumber(args, "price"));
                body.put("quantity", requirePositiveNumber(args, "quantity"));
                body.put("unit", requireString(args, "unit"));
            }
            return toolSuccess(priceService.comparePrice(validatedRequest(body, ComparePriceRequest.class).toQuery()));
        } catch (Exception e) {
            return toolError(e);
        }
    }

    /**
     * 试算或写入手动购买记录，是否入库由 dryRun 决定。
     *
     * @param exchange MCP 同步交换上下文
     * @param request 购买记录列表和试算标志
     * @return 逐条处理结果或校验错误
     */
    private McpSchema.CallToolResult handleRecordPurchase(McpSyncServerExchange exchange, McpSchema.CallToolRequest request) {
        try {
            Map<String, Object> args = arguments(request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("dryRun", requireBoolean(args, "dryRun"));
            body.put("records", requireRecordList(args, "records"));
            return toolSuccess(purchaseService.record(validatedRequest(body, RecordPurchaseRequest.class).toCommand()));
        } catch (Exception e) {
            return toolError(e);
        }
    }

    /**
     * 处理原始购买记录关键词检索工具调用。
     *
     * @param exchange MCP 同步交换上下文
     * @param request  工具调用请求
     * @return 工具调用结果，成功时 structuredContent 来自应用服务的结构化输出
     */
    private McpSchema.CallToolResult handleSearchPurchaseRecords(McpSyncServerExchange exchange,
                                                                 McpSchema.CallToolRequest request) {
        try {
            Map<String, Object> args = arguments(request);
            Map<String, Object> body = new LinkedHashMap<>();

            body.put("keyword", requireString(args, "keyword"));

            String productKeyword = optionalBlankAsNullString(args, "productKeyword");
            if (productKeyword != null) {
                body.put("productKeyword", productKeyword);
            }

            String owner = optionalBlankAsNullString(args, "owner");
            if (owner != null) {
                body.put("owner", owner);
            }

            Integer limit = optionalPositiveInteger(args, "limit");
            if (limit != null) {
                body.put("limit", limit);
            }

            String fromDate = optionalBlankAsNullString(args, "fromDate");
            if (fromDate != null) {
                body.put("fromDate", fromDate);
            }

            String toDate = optionalBlankAsNullString(args, "toDate");
            if (toDate != null) {
                body.put("toDate", toDate);
            }

            return toolSuccess(searchService.search(validatedRequest(body, SearchPurchaseRecordsRequest.class).toQuery()));
        } catch (Exception e) {
            return toolError(e);
        }
    }

    /**
     * 校验库存查询名称，并将库存应用服务的查询摘要转换为 MCP 结构化结果。
     *
     * @param exchange MCP 同步交换上下文，库存查询不修改会话状态
     * @param request 包含归一化商品名称的工具请求
     * @return 查询结果或可读的工具错误
     */
    private McpSchema.CallToolResult handleGetInventory(McpSyncServerExchange exchange,
                                                       McpSchema.CallToolRequest request) {
        try {
            Map<String, Object> args = arguments(request);
            String normalizedName = requireString(args, "normalizedName");
            if (args.size() != 1) {
                throw new ToolExecutionException("库存查询仅接受 normalizedName");
            }
            return toolSuccess(inventoryService.lookup(normalizedName));
        } catch (Exception exception) {
            return toolError(exception);
        }
    }

    /**
     * 按月份生成报告，成功时由报告服务写入本地 Markdown 文件。
     *
     * @param exchange MCP 同步交换上下文
     * @param request 包含报告目标月份的工具请求
     * @return 报告摘要或校验错误
     */
    private McpSchema.CallToolResult handleGenerateReport(McpSyncServerExchange exchange, McpSchema.CallToolRequest request) {
        try {
            Map<String, Object> args = arguments(request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("month", requireString(args, "month"));
            return toolSuccess(reportService.generatePriceReport(validatedRequest(body, GenerateReportRequest.class).month()));
        } catch (Exception e) {
            return toolError(e);
        }
    }

    /**
     * 使用同一 JSON 树生成 MCP 文本和结构化结果，保留表示未知库存等状态的显式空值。
     *
     * @param result 应用服务返回的非空对象
     * @return 文本和结构化字段一致的工具结果
     */
    private McpSchema.CallToolResult toolSuccess(Object result) {
        JsonNode resultJson = objectMapper.valueToTree(result);
        return McpSchema.CallToolResult.builder()
                .addTextContent(toJson(resultJson))
                .structuredContent(resultJson)
                .isError(false)
                .build();
    }

    private McpSchema.CallToolResult toolError(Exception e) {
        String message = e.getMessage() == null || e.getMessage().isBlank() ? "工具执行失败" : e.getMessage();
        return McpSchema.CallToolResult.builder()
                .addTextContent(message)
                .isError(true)
                .build();
    }

    private Map<String, Object> arguments(McpSchema.CallToolRequest request) {
        return request.arguments() == null ? Map.of() : request.arguments();
    }

    private String requireString(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value instanceof String text && !text.isBlank()) {
            return text.trim();
        }
        throw new ToolExecutionException(name + " 不能为空，必须是非空字符串");
    }

    private String optionalString(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof String text && !text.isBlank()) {
            return text.trim();
        }
        throw new ToolExecutionException(name + " 提供时必须是非空字符串");
    }

    /**
     * 读取可选字符串参数，并将空字符串按未传处理。
     *
     * @param args 工具入参
     * @param name 参数名
     * @return trim 后的字符串；未传或空白时返回 null
     */
    private String optionalBlankAsNullString(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            String trimmed = text.trim();
            return trimmed.isEmpty() ? null : trimmed;
        }
        throw new ToolExecutionException(name + " 提供时必须是字符串");
    }

    /**
     * 读取可选正整数参数。
     *
     * @param args 工具入参
     * @param name 参数名
     * @return 正整数；未传时返回 null
     */
    private Integer optionalPositiveInteger(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value == null) {
            return null;
        }
        BigDecimal number;
        if (value instanceof Number numericValue) {
            number = new BigDecimal(numericValue.toString());
        } else if (value instanceof String text && !text.isBlank()) {
            try {
                number = new BigDecimal(text.trim());
            } catch (NumberFormatException e) {
                throw new ToolExecutionException(name + " 必须是正整数");
            }
        } else {
            throw new ToolExecutionException(name + " 必须是正整数");
        }
        if (number.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ToolExecutionException(name + " 必须是正整数");
        }
        try {
            return number.intValueExact();
        } catch (ArithmeticException e) {
            throw new ToolExecutionException(name + " 必须是正整数");
        }
    }

    private BigDecimal requirePositiveNumber(Map<String, Object> args, String name) {
        Object value = args.get(name);
        BigDecimal number;
        if (value instanceof Number numericValue) {
            number = new BigDecimal(numericValue.toString());
        } else if (value instanceof String text && !text.isBlank()) {
            try {
                number = new BigDecimal(text.trim());
            } catch (NumberFormatException e) {
                throw new ToolExecutionException(name + " 必须是正数");
            }
        } else {
            throw new ToolExecutionException(name + " 必须是正数");
        }
        if (number.compareTo(BigDecimal.ZERO) <= 0) {
            throw new ToolExecutionException(name + " 必须是正数");
        }
        return number;
    }

    private boolean requireBoolean(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value instanceof Boolean bool) {
            return bool;
        }
        throw new ToolExecutionException(name + " 必须是 boolean");
    }

    private List<?> requireRecordList(Map<String, Object> args, String name) {
        Object value = args.get(name);
        if (value instanceof List<?> list && !list.isEmpty()) {
            return list;
        }
        throw new ToolExecutionException(name + " 必填且不能为空数组");
    }

    private String toJson(JsonNode data) {
        try {
            return objectMapper.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            return String.valueOf(data);
        }
    }

    private static McpSchema.ToolAnnotations toolAnnotations(String title,
                                                             boolean readOnly,
                                                             boolean destructive,
                                                             boolean idempotent) {
        return new McpSchema.ToolAnnotations(title, readOnly, destructive, idempotent, false, null);
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties) {
        return objectSchema(properties, List.of());
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    @SafeVarargs
    private static Map<String, Object> properties(Map.Entry<String, Object>... entries) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : entries) {
            properties.put(entry.getKey(), entry.getValue());
        }
        return properties;
    }

    private static Map.Entry<String, Object> property(String name, Map<String, Object> schema) {
        return Map.entry(name, schema);
    }

    private static Map<String, Object> stringSchema(String description) {
        return Map.of("type", "string", "description", description);
    }

    private static Map<String, Object> numberSchema(String description) {
        return Map.of("type", "number", "description", description);
    }

    /**
     * 构建整数类型 JSON Schema。
     *
     * @param description 字段说明
     * @return integer schema
     */
    private static Map<String, Object> integerSchema(String description) {
        return Map.of("type", "integer", "description", description);
    }

    private static Map<String, Object> nullableNumberSchema(String description) {
        return Map.of("type", List.of("number", "null"), "description", description);
    }

    private static Map<String, Object> nullableStringSchema(String description) {
        return Map.of("type", List.of("string", "null"), "description", description);
    }

    private static Map<String, Object> nullableObjectSchema(Map<String, Object> properties) {
        Map<String, Object> schema = objectSchema(properties);
        schema.put("type", List.of("object", "null"));
        return schema;
    }

    /**
     * 定义价格判断引用的历史记录字段，归属人只用于溯源。
     *
     * @return 价格证据中单条记录的 JSON Schema
     */
    private static Map<String, Object> sourceRecordOutputSchema() {
        return objectSchema(properties(
                property("recordId", nullableNumberSchema("历史记录 ID")),
                property("role", stringSchema("证据角色")),
                property("purchaseDate", nullableStringSchema("购买日期")),
                property("productName", stringSchema("历史记录商品名称")),
                property("price", nullableNumberSchema("历史记录统计金额")),
                property("quantity", nullableNumberSchema("统一口径数量")),
                property("unit", nullableStringSchema("统一口径单位")),
                property("unitPrice", nullableNumberSchema("统一口径单位价格")),
                property("unitPriceUnit", nullableStringSchema("单位价格口径单位")),
                property("originalQuantity", nullableNumberSchema("原始记录数量")),
                property("originalUnit", nullableStringSchema("原始记录单位")),
                property("owner", nullableStringSchema("历史购买记录的订单归属人，仅用于溯源"))
        ));
    }

    /**
     * 构建 search_purchase_records 返回记录明细的 JSON Schema。
     *
     * @return 原始购买记录明细 schema
     */
    private static Map<String, Object> searchPurchaseRecordItemOutputSchema() {
        return objectSchema(properties(
                property("recordId", nullableNumberSchema("购买记录 ID")),
                property("orderTime", nullableStringSchema("订单发生时间")),
                property("platform", nullableStringSchema("购买平台")),
                property("owner", nullableStringSchema("订单归属人，仅用于溯源和原始记录检索过滤")),
                property("productName", stringSchema("原始商品名称")),
                property("sku", nullableStringSchema("商品规格或 SKU")),
                property("category", nullableStringSchema("一级商品分类")),
                property("subCategory", nullableStringSchema("二级商品分类")),
                property("quantity", nullableNumberSchema("原始数量")),
                property("unit", nullableStringSchema("原始数量单位")),
                property("totalAmount", nullableNumberSchema("统计总金额")),
                property("currency", nullableStringSchema("交易币种")),
                property("normalizedName", nullableStringSchema("记录中已有的归一化名称，不代表可靠价格基线")),
                property("unitPrice", nullableNumberSchema("记录中已有的单位价格，允许为空")),
                property("shopName", nullableStringSchema("该条记录的店铺名称，未记录时为空"))
        ));
    }

    private static Map<String, Object> recordPurchaseInputSchema() {
        return objectSchema(properties(
                property("productName", stringSchema("商品名称")),
                property("normalizedName", stringSchema("用户显式提供的归一化商品名称，可选；为空时由后端规则归一化")),
                property("price", numberSchema("购买总价")),
                property("quantity", numberSchema("购买数量")),
                property("unit", stringSchema("数量单位")),
                property("platform", stringSchema("购买平台，可选，缺省为 MANUAL")),
                property("purchaseDate", stringSchema("购买日期 yyyy-MM-dd，可选")),
                property("owner", stringSchema("订单归属人，可选，缺省为 jtxw，用于溯源和重复检测辅助")),
                property("shopName", stringSchema("店铺名称，可选")),
                property("sku", stringSchema("商品规格或 SKU，可选")),
                property("note", stringSchema("备注，可选")),
                property("sourceText", stringSchema("自然语言原文，可选")),
                property("confirmOutOfRange", booleanSchema("是否确认接受偏离历史价格区间的样本，可选，默认 false"))
        ), List.of("productName", "price", "quantity", "unit"));
    }

    private static Map<String, Object> recordPurchaseOutputSchema() {
        return objectSchema(properties(
                property("recordId", nullableNumberSchema("购买记录 ID；dryRun 时为空")),
                property("productName", stringSchema("原始商品名称")),
                property("normalizedName", stringSchema("标准化商品名称")),
                property("price", numberSchema("购买总价")),
                property("quantity", numberSchema("最终入库数量")),
                property("unit", stringSchema("最终入库单位")),
                property("unitPrice", numberSchema("单位价格")),
                property("decision", stringSchema("统计决策，include 或 exclude")),
                property("reviewRequired", booleanSchema("是否需要人工复核")),
                property("reviewReasons", arraySchema(stringSchema("复核原因")))
        ));
    }

    private static Map<String, Object> arraySchema(Map<String, Object> itemSchema) {
        return Map.of("type", "array", "items", itemSchema);
    }

    private static Map<String, Object> booleanSchema(String description) {
        return Map.of("type", "boolean", "description", description);
    }
}
