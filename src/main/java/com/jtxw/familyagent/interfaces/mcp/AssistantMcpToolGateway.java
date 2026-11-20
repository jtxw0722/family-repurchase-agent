package com.jtxw.familyagent.interfaces.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jtxw.familyagent.application.AssistantToolGateway;
import com.jtxw.familyagent.infrastructure.llm.LlmTool;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 17:32:01
 * @Description: 将同进程的 MCP 工具适配到网页助手，收敛模型数据并保护需要确认的入库操作
 */
@Component
public class AssistantMcpToolGateway implements AssistantToolGateway {
    /** 比价回复需要的字段，无原始订单或订单归属人的明细。 */
    private static final List<String> PRICE_SUMMARY_FIELDS =
            List.of("mode", "normalizedName", "current", "baseline", "decision", "warnings");

    /** 支持回答明细查询的字段，省略数据库主键和未被指定的归属人。 */
    private static final List<String> SEARCH_RECORD_FIELDS =
            List.of("orderTime", "platform", "productName", "sku", "quantity", "unit", "totalAmount",
                    "currency", "normalizedName", "unitPrice", "shopName");

    /** 常见中文物理单位与同倍率标准写法，转换时数量无需变化。 */
    private static final Map<String, String> UNIT_ALIASES =
            Map.of("公斤", "kg", "千克", "kg", "克", "g", "升", "L", "毫升", "ml");

    /** 用于读取 JSON 对象的类型信息。 */
    private static final TypeReference<Map<String, Object>> JSON_OBJECT_TYPE = new TypeReference<>() { };

    /** 聊天可执行的 MCP 工具规格，以同一注册器的工具名为键。 */
    private final Map<String, SyncToolSpecification> specifications;

    /** 交给模型的工具定义，复用 MCP 的名称、说明和参数约束。 */
    private final List<LlmTool> definitions;

    /** 工具参数读取器，保留金额十进制精度并拒绝尾随 JSON。 */
    private final ObjectReader argumentReader;

    /** 用于生成经过字段筛选的工具输出。 */
    private final ObjectMapper objectMapper;

    /**
     * 复用同一 MCP 注册器的工具清单，使网页与外部 MCP 的工具契约保持一致。
     *
     * @param mcpTools MCP 工具规格提供者
     * @param objectMapper 工具参数及结果 JSON 转换器
     */
    public AssistantMcpToolGateway(RepurchaseMcpTools mcpTools, ObjectMapper objectMapper) {
        List<SyncToolSpecification> registeredTools = mcpTools.repurchaseToolSpecifications();
        this.specifications = registeredTools.stream().collect(Collectors.toUnmodifiableMap(
                specification -> specification.tool().name(), specification -> specification));
        this.objectMapper = objectMapper;
        this.argumentReader = objectMapper.readerFor(JSON_OBJECT_TYPE)
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.definitions = registeredTools.stream().map(this::toDefinition).toList();
    }

    @Override
    public List<LlmTool> tools() {
        return definitions;
    }

    @Override
    public Result execute(LlmTool.Call call, boolean confirmed) {
        SyncToolSpecification specification = specifications.get(call.name());
        if (specification == null) {
            return toolError("未知的复购工具。");
        }

        Map<String, Object> arguments;
        try {
            arguments = argumentReader.readValue(call.arguments());
        } catch (JsonProcessingException exception) {
            return toolError("工具参数必须是有效的 JSON 对象。");
        }
        if (arguments == null || !specification.tool().inputSchema().properties().keySet().containsAll(arguments.keySet())) {
            return toolError("工具参数包含未定义的字段，请按工具定义重新传入。");
        }

        if ("import_file".equals(call.name()) && !confirmed) {
            if (!(arguments.get("filePath") instanceof String path) || path.isBlank()) {
                return toolError("请提供服务器允许导入目录下的 CSV 或 Excel 文件路径。");
            }
            String details = path.strip();
            if (arguments.get("owner") instanceof String owner && !owner.isBlank()) {
                details += "\n订单归属人：" + owner.strip();
            }
            return pending(call, "确认导入", details, objectMapper.createObjectNode());
        }

        if ("record_purchase".equals(call.name())) {
            // 聊天确认保存并不等同于价格异常复核，复核仍由记录页面处理。
            ObjectNode safeArguments = objectMapper.valueToTree(arguments);
            for (JsonNode record : safeArguments.path("records")) {
                if (record instanceof ObjectNode recordData) {
                    recordData.remove("confirmOutOfRange");
                    String unit = recordData.path("unit").textValue();
                    if (unit != null) {
                        recordData.put("unit", standardUnit(unit));
                    }
                }
            }
            boolean needsConfirmation = Boolean.FALSE.equals(arguments.get("dryRun")) && !confirmed;
            if (needsConfirmation) {
                safeArguments.put("dryRun", true);
            }
            JsonNode data = invoke(specification, objectMapper.convertValue(safeArguments, JSON_OBJECT_TYPE));
            if (data == null) {
                return toolError("录入参数无效，请核对商品名称、总价、数量、单位或日期。");
            }
            if (needsConfirmation) {
                String details = recordDetails(safeArguments.path("records"));
                int reviewCount = data.path("reviewCount").asInt();
                if (reviewCount > 0) {
                    details += "\n预计待复核 " + reviewCount + " 条";
                }
                return pending(call, "确认录入", details, data);
            }
            return new Result(data.toString(), null);
        }

        if ("compare_price".equals(call.name()) && arguments.get("unit") instanceof String unit) {
            arguments.put("unit", standardUnit(unit));
        }
        JsonNode data = invoke(specification, arguments);
        if (data == null) {
            return toolError(switch (call.name()) {
                case "import_file" -> "导入失败，请检查服务器上的文件是否存在、位于允许导入的目录内且格式正确。";
                case "generate_report" -> "生成报告失败，请检查月份是否为 yyyy-MM 以及服务器报告目录是否可写。";
                case "search_purchase_records" -> "检索失败，请核对关键词和日期范围。";
                default -> "查询未成功，请核对商品名称、报价和计量单位。";
            });
        }
        JsonNode summary = switch (call.name()) {
            case "compare_price" -> selectFields(data, PRICE_SUMMARY_FIELDS);
            case "search_purchase_records" -> searchSummary(data);
            default -> data;
        };
        return new Result(summary.toString(), null);
    }

    /**
     * 将自然语言中的同倍率物理单位别名映射为工具使用的单位。
     *
     * @param unit 模型提供的单位，非空
     * @return 标准写法或原单位，保留计数及包装单位供业务层校验
     */
    private String standardUnit(String unit) {
        String trimmed = unit.strip();
        return UNIT_ALIASES.getOrDefault(trimmed, trimmed);
    }

    /**
     * 在进程内调用 MCP 工具，沿用已有参数校验和应用服务。
     *
     * @param specification 已注册的工具
     * @param arguments 工具参数
     * @return 成功时为 JSON 数据，参数或执行失败时为空
     */
    private JsonNode invoke(SyncToolSpecification specification, Map<String, Object> arguments) {
        CallToolResult result = specification.callHandler().apply(null,
                new CallToolRequest(specification.tool().name(), arguments));
        return !Boolean.TRUE.equals(result.isError()) && result.structuredContent() instanceof JsonNode data
                ? data : null;
    }

    /**
     * 为写操作生成固定确认信息，模型只收到待确认状态和可选试算数据。
     *
     * @param call 服务器待保存的精确调用
     * @param label 确认按钮文案
     * @param details 用户核对的参数摘要
     * @param preview 试算结果或空对象
     * @return 需要用户确认的工具结果
     */
    private Result pending(LlmTool.Call call, String label, String details, JsonNode preview) {
        ObjectNode result = objectMapper.createObjectNode().put("requiresConfirmation", true);
        result.set("preview", preview);
        return new Result(result.toString(), new Confirmation(call, label, details));
    }

    /**
     * 将通过试算的原始请求格式化为供用户核对的文本。
     *
     * @param records 已通过录入工具试算的原始请求记录数组
     * @return 每条记录的商品、数量、总价和明确传入的购买信息
     */
    private String recordDetails(JsonNode records) {
        return StreamSupport.stream(records.spliterator(), false)
                .map(record -> "%s · %s %s · %s 元%s".formatted(record.path("productName").asText(),
                        record.path("quantity").asText(), record.path("unit").asText(),
                        record.path("price").asText(),
                        List.of("purchaseDate", "platform", "owner", "shopName").stream()
                                .map(field -> record.path(field).asText(""))
                                .filter(value -> !value.isBlank())
                                .map(value -> " · " + value)
                                .collect(Collectors.joining())))
                .collect(Collectors.joining("\n"));
    }

    /**
     * 保留检索总数和所需订单字段，避免回传无关的内部字段。
     *
     * @param data 检索工具原始结构化输出
     * @return 供模型使用的检索结果
     */
    private ObjectNode searchSummary(JsonNode data) {
        ObjectNode summary = selectFields(data, List.of("keyword", "scope", "owner", "matchedCount",
                "returnedCount", "warnings"));
        var records = summary.putArray("records");
        data.path("records").forEach(record -> records.add(selectFields(record, SEARCH_RECORD_FIELDS)));
        return summary;
    }

    /**
     * 按字段名单生成 JSON 摘要。
     *
     * @param data 工具的结构化结果
     * @param fields 可以转发的字段名
     * @return 新建的摘要对象
     */
    private ObjectNode selectFields(JsonNode data, List<String> fields) {
        ObjectNode summary = objectMapper.createObjectNode();
        fields.forEach(field -> summary.set(field, data.path(field)));
        return summary;
    }

    /**
     * 将 MCP 输入契约转换为模型的函数定义。可选空值使用省略字段表示，
     * 避免供应商在生成带 null 联合类型的字段时输出残缺的参数。
     *
     * @param specification 已注册的 MCP 工具
     * @return 供应商无关的工具定义
     */
    private LlmTool toDefinition(SyncToolSpecification specification) {
        var tool = specification.tool();
        ObjectNode schema = objectMapper.valueToTree(tool.inputSchema());
        schema.path("properties").forEach(property -> {
            JsonNode type = property.path("type");
            if (property instanceof ObjectNode field && type.isArray() && type.size() == 2
                    && "null".equals(type.get(1).asText())) {
                field.put("type", type.get(0).asText());
            }
        });
        return new LlmTool(tool.name(), tool.description(),
                objectMapper.convertValue(schema, JSON_OBJECT_TYPE));
    }

    /**
     * 生成面向模型的可读错误，隐藏后端异常和用户数据。
     *
     * @param message 可回传的错误摘要
     * @return 带 error 字段的 JSON
     */
    private Result toolError(String message) {
        return new Result(objectMapper.createObjectNode().put("error", message).toString(), null);
    }
}
