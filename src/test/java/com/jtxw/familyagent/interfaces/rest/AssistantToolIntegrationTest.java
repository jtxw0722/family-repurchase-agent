package com.jtxw.familyagent.interfaces.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jtxw.familyagent.application.ParseOrderImageApplicationService;
import com.jtxw.familyagent.domain.model.ParseOrderImageResult;
import com.jtxw.familyagent.domain.model.ParsedPurchaseCandidate;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * @Author: jtxw
 * @Date: 2026/11/21 06:16:54
 * @Description: 验证网页聊天与 MCP 工具联动，覆盖实际 SQLite 查询、文件报告和一次性入库确认
 */
@SpringBootTest(properties = "spring.config.import=optional:classpath:assistant-test-no-env.properties")
@AutoConfigureMockMvc
class AssistantToolIntegrationTest {
    /** 模拟供应商用于解析请求的 JSON 转换器。 */
    private static final ObjectMapper MODEL_JSON = new ObjectMapper();

    /** 保存一次问题的第一条模型请求，供断言工具定义和上海日期。 */
    private static final AtomicReference<JsonNode> FIRST_MODEL_REQUEST = new AtomicReference<>();

    /** 保存工具执行后发送的模型请求，供断言实际查询结果。 */
    private static final AtomicReference<JsonNode> FOLLOW_UP_REQUEST = new AtomicReference<>();

    /** 模拟支持流式函数调用的供应商，绑定系统分配的回环端口。 */
    private static final HttpServer MODEL_SERVER = startModelServer();

    /** 测试数据库路径，每次 Spring 测试实例运行时重新生成。 */
    private static final String DATABASE_URL = "jdbc:sqlite:./target/assistant-tools-" + UUID.randomUUID() + ".sqlite";

    /** 与真实报告目录隔离的测试输出路径。 */
    private static final Path REPORT_DIR = Path.of("target", "assistant-reports-" + UUID.randomUUID());

    /** 一像素 PNG，有效图片 data URL，模型测试中由模拟服务读取。 */
    private static final String TEST_SCREENSHOT = "data:image/png;base64,"
            + "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aAScAAAAASUVORK5CYII=";

    /** 模拟模型最后接收的图片请求，用于检查图片消息协议。 */
    private static final AtomicReference<JsonNode> IMAGE_MODEL_REQUEST = new AtomicReference<>();

    /** 原订单识别接口的模拟结果，可独立触发和检验回退路径。 */
    @MockitoBean
    private ParseOrderImageApplicationService fallbackRecognition;

    /** 完整 Spring MVC 聊天及库存接口。 */
    @Autowired
    private MockMvc mvc;

    /** 应用侧 JSON 转换器。 */
    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbc;

    /**
     * 使用隔离库和模拟模型，防止测试调用实际供应商或读取家庭库。
     *
     * @param registry 测试属性注册器
     */
    @DynamicPropertySource
    static void configureAssistant(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DATABASE_URL);
        registry.add("family-agent.assistant.base-url", () -> "http://127.0.0.1:" + MODEL_SERVER.getAddress().getPort());
        registry.add("family-agent.assistant.model", () -> "stub-model");
        registry.add("family-agent.assistant.api-key", () -> "stub-key");
        registry.add("family-agent.reports-dir", REPORT_DIR::toString);
    }

    /** 关闭本测试的模拟模型 HTTP 服务。 */
    @AfterAll
    static void stopModelServer() {
        MODEL_SERVER.stop(0);
    }

    @Test
    void publicPresetsOnlyExposeStarterQuestionsAndImportModes() throws Exception {
        var response = mvc.perform(get("/api/assistant/prompt-presets"))
                .andExpect(status().isOk()).andReturn().getResponse();
        var presets = objectMapper.readTree(response.getContentAsByteArray());
        assertThat(presets.size()).isEqualTo(2);
        assertThat(presets.path("starters").isArray()).isTrue();
        assertThat(presets.path("starters")).isNotEmpty();
        for (String mode : List.of("smart", "repeat", "all", "custom")) {
            assertThat(presets.path("importModes").path(mode).asText()).isNotBlank();
        }
        mvc.perform(get("/prompts/assistant-chat/v1/system.md")).andExpect(status().isNotFound());
    }

    /**
     * 同一条问题请求查价和查库存，包含拆包、多工具和越权工具，验证回填与最终流式文本。
     *
     * @throws Exception 模拟 HTTP、数据库或 JSON 操作失败时抛出
     */
    @Test
    void shouldUseInventoryAndPriceToolsInSameStreamingQuestion() throws Exception {
        postJson("/api/tools/import-file", Map.of("filePath", "examples/sample_orders.csv"));
        JsonNode products = objectMapper.readTree(mvc.perform(get("/api/inventory/products"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        long productId = StreamSupport.stream(products.spliterator(), false)
                .filter(product -> "猫砂".equals(product.path("normalized_name").asText()))
                .findFirst().orElseThrow().path("id").asLong();
        JsonNode inventory = postJson("/api/inventory",
                Map.of("requestKey", "test-receipt", "normalizedProductId", productId, "quantity", 5, "unit", "kg"));
        postJson("/api/inventory/" + inventory.path("id").asLong() + "/settings",
                Map.of("requestKey", "test-settings", "source", "MANUAL", "referenceQuantity", 1,
                        "referenceUnit", "kg", "referenceDays", 1, "leadDays", 3));

        byte[] response = mvc.perform(post("/api/assistant/chat/stream").contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(Map.of("message", "猫砂 49.9 元 10 公斤，家里够用到周末吗？要不要趁现在买？"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();

        assertThat(new String(response, StandardCharsets.UTF_8).lines().map(this::readJson).toList())
                .containsExactly(readJson("{\"delta\":\"预计还能用 5 天。\"}"),
                        readJson("{\"delta\":\"报价为 4.99 元/kg。\"}"), readJson("{\"done\":true}"));

        JsonNode first = FIRST_MODEL_REQUEST.get();
        List<String> toolNames = StreamSupport.stream(first.path("tools").spliterator(), false)
                .map(tool -> tool.path("function").path("name").asText()).toList();
        assertThat(toolNames).containsExactlyInAnyOrder("get_inventory", "compare_price", "search_purchase_records",
                "record_purchase", "import_file", "generate_report");
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        assertThat(first.path("messages").get(0).path("content").asText()).contains(today.toString(),
                today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY)).toString());

        JsonNode messages = FOLLOW_UP_REQUEST.get().path("messages");
        assertThat(messages.get(2).path("reasoning_content").asText()).isEqualTo("查询两项");
        assertThat(messages.get(2).path("tool_calls").get(2).path("function").path("arguments").asText()).isEqualTo("{}");
        assertThat(List.of(messages.get(3).path("tool_call_id").asText(),
                messages.get(4).path("tool_call_id").asText(), messages.get(5).path("tool_call_id").asText()))
                .containsExactly("stock", "price", "write");
        JsonNode stock = readJson(messages.get(3).path("content").asText());
        assertThat(stock.path("estimatedQuantity").decimalValue()).isEqualByComparingTo("5");
        assertThat(stock.path("remainingDays").asInt()).isEqualTo(5);
        assertThat(stock.path("depletionDate").asText()).isEqualTo(today.plusDays(5).toString());
        JsonNode price = readJson(messages.get(4).path("content").asText());
        assertThat(price.path("current").path("unitPrice").decimalValue()).isEqualByComparingTo("4.99");
        assertThat(price.path("baseline").path("historicalMin").decimalValue()).isEqualByComparingTo("6.8");
        assertThat(price.has("evidence")).isFalse();
        assertThat(readJson(messages.get(5).path("content").asText()).hasNonNull("error")).isTrue();
    }

    @Test
    void shouldNotInjectWeekendIntoStockpileQuestionWithoutTimeHorizon() throws Exception {
        String question = "猫粮106元2.5kg，价格合适吗？目前需要囤货吗？";
        String previousAnswer = "库存足够用到本周末。";
        mvc.perform(post("/api/assistant/chat/stream").contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(Map.of("message", question, "history", List.of(
                                Map.of("question", "猫粮还有多少？", "answer", previousAnswer))))))
                .andExpect(status().isOk());

        JsonNode messages = FIRST_MODEL_REQUEST.get().path("messages");
        assertThat(messages.get(0).path("content").asText())
                .contains("目前是否需要囤货", "勿把之前助手提及的日期当成用户的目标")
                .doesNotContain("周末", "周日");
        assertThat(messages.get(2).path("content").asText()).isEqualTo(previousAnswer);
        assertThat(messages.get(3).path("content").asText()).isEqualTo(question);
    }

    /**
     * 品牌与商品联合查询时，总匹配数包含未返回的匹配行，排除同品牌其他商品。
     *
     * @throws Exception 测试请求或 JSON 解析失败时抛出
     */
    @Test
    void shouldCountMatchingBrandAndProductEvenWhenOnlyOneRowReturned() throws Exception {
        postJson("/api/tools/record-purchase", Map.of("dryRun", false, "records", List.of(
                Map.of("productName", "鲜朗 低温烘焙鸡肉猫粮", "quantity", 1, "unit", "kg", "price", 60),
                Map.of("productName", "鲜朗 成猫全价猫粮", "quantity", 2, "unit", "kg", "price", 100),
                Map.of("productName", "鲜朗 混合猫砂", "quantity", 6, "unit", "kg", "price", 45))));
        List<JsonNode> events = chatEvents(ask("我买过几次鲜朗猫粮？"));
        assertThat(events.get(0).path("delta").asText()).contains("2 条");
        JsonNode summary = latestToolOutput();
        JsonNode searchDefinition = StreamSupport.stream(FIRST_MODEL_REQUEST.get().path("tools").spliterator(), false)
                .map(tool -> tool.path("function"))
                .filter(tool -> "search_purchase_records".equals(tool.path("name").asText()))
                .findFirst().orElseThrow();
        assertThat(searchDefinition.path("parameters").path("properties").path("productKeyword").path("type").asText())
                .isEqualTo("string");
        assertThat(summary.path("matchedCount").asInt()).isEqualTo(2);
        assertThat(summary.path("returnedCount").asInt()).isOne();
        assertThat(summary.path("records").get(0).path("productName").asText()).contains("猫粮");
    }

    /**
     * 两个入库工具只在页面确认后执行，确认标识限制在当前会话并且只能使用一次。
     *
     * @throws Exception 测试请求或 JSON 解析失败时抛出
     */
    @Test
    void shouldConfirmRecordAndImportOnceInTheSameSession() throws Exception {
        MvcResult record = ask("记一笔测试购买");
        JsonNode recordOption = chatEvents(record).get(1).path("confirmations").get(0);
        assertThat(recordOption.path("details").asText()).contains("测试专用混合猫砂");
        assertThat(latestToolOutput().path("preview").path("savedCount").asInt()).isZero();
        assertThat(latestToolOutput().path("preview").path("records").get(0).path("unit").asText()).isEqualTo("kg");
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", "测试专用混合猫砂"))
                .path("matchedCount").asInt()).isZero();
        confirm(recordOption, new MockHttpSession(), 409);
        MockHttpSession recordSession = (MockHttpSession) record.getRequest().getSession(false);
        assertThat(confirm(recordOption, recordSession, 200).path("savedCount").asInt()).isOne();
        confirm(recordOption, recordSession, 409);

        MvcResult file = ask("导入测试文件");
        JsonNode fileOption = chatEvents(file).get(1).path("confirmations").get(0);
        assertThat(fileOption.path("label").asText()).isEqualTo("确认导入");
        assertThat(fileOption.path("details").asText()).contains("examples/sample_orders.csv");
        MockHttpSession importSession = (MockHttpSession) file.getRequest().getSession(false);
        assertThat(confirm(fileOption, importSession, 200).path("totalCount").asInt()).isEqualTo(5);
        confirm(fileOption, importSession, 409);
    }

    /**
     * 月报工具直接生成文件，并将结果交给模型。
     *
     * @throws Exception 测试请求失败时抛出
     */
    @Test
    void shouldGenerateMonthlyReportThroughChat() throws Exception {
        assertThat(chatEvents(ask("生成 2026 年 5 月测试报告"))).hasSize(2);
        assertThat(latestToolOutput().path("month").asText()).isEqualTo("2026-05");
        assertThat(Files.exists(REPORT_DIR.resolve("2026-05.md"))).isTrue();
    }

    /**
     * 截图必须先展示识别数据，且只有本浏览器会话确认后才能产生记录和库存。
     */
    @Test
    void shouldSaveAndSyncScreenshotOnlyAfterConfirmation() throws Exception {
        MvcResult response = uploadScreenshot("按截图保存洗衣液");
        assertThat(IMAGE_MODEL_REQUEST.get().path("messages").get(1).path("content").get(1)
                .path("image_url").path("url").asText()).isEqualTo(TEST_SCREENSHOT);
        List<JsonNode> events = chatEvents(response);
        assertThat(events.get(0).path("delta").asText()).isEqualTo("识别到 1 条待保存的购买记录，请核对后确认。");
        JsonNode option = events.get(1).path("confirmations").get(0);
        assertThat(option.path("label").asText()).isEqualTo("确认保存并同步库存");
        assertThat(option.path("purchasePreviews").path(0).path(0).path("label").asText()).isEqualTo("归一化");
        assertThat(previewField(option, "归一化")).isEqualTo("洗衣液");
        assertThat(previewField(option, "商品")).isEqualTo("截图回归测试洗衣液");
        assertThat(previewField(option, "数量")).isEqualTo("2 L");
        assertThat(previewField(option, "实付总价")).isEqualTo("59.90 元");
        assertThat(previewField(option, "折算单价")).isEqualTo("59.90 元 ÷ 2 L = 29.95 元/L");
        assertThat(option.path("purchasePreviews").path(0).findValuesAsText("label")).doesNotContain("统计决策");
        assertThat(previewField(option, "库存")).isEqualTo("确认后预计同步");
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", "截图回归测试洗衣液"))
                .path("matchedCount").asInt()).isZero();
        assertThat(postJson("/api/inventory/lookup", Map.of("normalizedName", "洗衣液"))
                .path("tracked").asBoolean()).isFalse();
        confirm(option, new MockHttpSession(), 409);
        MockHttpSession session = (MockHttpSession) response.getRequest().getSession(false);
        JsonNode saved = confirm(option, session, 200);
        assertThat(saved.path("savedCount").asInt()).isOne();
        assertThat(saved.path("inventorySyncedCount").asInt()).isOne();
        assertThat(postJson("/api/inventory/lookup", Map.of("normalizedName", "洗衣液"))
                .path("estimatedQuantity").decimalValue()).isEqualByComparingTo("2");
        confirm(option, session, 409);
    }

    @Test
    void shouldCompareCheckoutScreenshotWithoutAnOrderDraftOrChangesToHistory() throws Exception {
        jdbc.update("""
                INSERT INTO normalization_rules(rule_code, normalized_name, standard_unit, unit_family,
                                                priority, created_at, updated_at)
                VALUES ('screenshot_quote_test', '挂抽测试纸巾', '抽', 'draw_count', 500, datetime('now'), datetime('now'))
                """);
        jdbc.update("""
                INSERT INTO normalization_rule_keywords(rule_id, keyword, match_type, created_at, updated_at)
                SELECT id, '挂抽测试纸巾', 'include', datetime('now'), datetime('now')
                FROM normalization_rules WHERE rule_code = 'screenshot_quote_test'
                """);
        postJson("/api/tools/record-purchase", Map.of("dryRun", false, "records", List.of(
                Map.of("productName", "历史挂抽测试纸巾 A", "price", 22.5, "quantity", 3000, "unit", "抽"),
                Map.of("productName", "历史挂抽测试纸巾 B", "price", 24, "quantity", 3000, "unit", "抽"),
                Map.of("productName", "历史挂抽测试纸巾 C", "price", 27, "quantity", 3000, "unit", "抽"))));
        int purchases = jdbc.queryForObject("SELECT COUNT(*) FROM purchase_records", Integer.class);
        int inventory = jdbc.queryForObject("SELECT COUNT(*) FROM inventory_items", Integer.class);
        int inventoryLinks = jdbc.queryForObject("SELECT COUNT(*) FROM inventory_purchase_links", Integer.class);

        List<JsonNode> events = chatEvents(uploadScreenshot(""));

        assertThat(events).hasSize(2);
        assertThat(events.get(0).path("delta").asText()).contains("截图比价", "归一化商品：挂抽测试纸巾", "12提×250抽",
                "32.16 元** ÷ 3000 抽", "0.01072 元/抽", "20.70 元** ÷ 3000 抽", "0.0069 元/抽",
                "价格判断：偏贵", "如果商品页报价可用，价格判断为 **好价**", "0.0075 元/抽", "0.008 元/抽", "3 条参考记录");
        assertThat(events.get(1)).isEqualTo(readJson("{\"done\":true}"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM purchase_records", Integer.class)).isEqualTo(purchases);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_items", Integer.class)).isEqualTo(inventory);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM inventory_purchase_links", Integer.class)).isEqualTo(inventoryLinks);
        verifyNoInteractions(fallbackRecognition);
    }

    @Test
    void shouldAskForTheApplicablePriceWhenScreenshotPricesAreAmbiguous() throws Exception {
        List<JsonNode> events = chatEvents(uploadScreenshot("模糊报价图"));

        assertThat(events).hasSize(2);
        assertThat(events.get(0).path("delta").asText()).contains("要比较的当前总价").doesNotContain("价格判断");
        assertThat(events.get(1)).isEqualTo(readJson("{\"done\":true}"));
    }

    @Test
    void shouldUseProductPageOfferAndNormalizeHangingTissuesByTitle() throws Exception {
        List<JsonNode> events = chatEvents(uploadScreenshot("帮我比价，模拟商品页"));

        assertThat(events).hasSize(2);
        assertThat(events.get(0).path("delta").asText()).contains("归一化商品：纸巾", "商品页报价", "20.70 元", "0.0069 元/抽")
                .doesNotContain("结算区显示价");
        assertThat(events.get(1)).isEqualTo(readJson("{\"done\":true}"));
    }

    @Test
    void shouldKeepExplicitScreenshotPriceRequestReadOnlyWhenVisionIsUnavailable() throws Exception {
        List<JsonNode> events = chatEvents(uploadScreenshot("模拟模型拒绝图片，请帮我比价"));

        assertThat(events).hasSize(2);
        assertThat(events.get(0).path("delta").asText()).contains("未能从截图提取比价信息");
        assertThat(events.get(1)).isEqualTo(readJson("{\"done\":true}"));
        verifyNoInteractions(fallbackRecognition);
    }

    @Test
    void shouldReplaceScreenshotConfirmationAfterCorrectingProductAndShopInChat() throws Exception {
        MvcResult upload = uploadScreenshot("更正已识别订单测试");
        MockHttpSession session = (MockHttpSession) upload.getRequest().getSession(false);
        List<JsonNode> initial = chatEvents(upload);
        JsonNode original = initial.get(1).path("confirmations").get(0);
        String originalDraft = initial.get(2).path("orderDraftId").asText();
        assertThat(originalDraft).isNotBlank();

        List<JsonNode> renamed = correctOrderInChat(session, originalDraft, "它叫扑岛矿野测试专用");
        JsonNode renameOption = renamed.get(1).path("confirmations").get(0);
        assertThat(previewField(renameOption, "商品")).isEqualTo("扑岛矿野测试专用");
        assertThat(previewField(renameOption, "归一化")).isEqualTo("猫粮");
        confirm(original, session, 409);

        String name = "更正后的截图猫粮商品";
        String shop = "更正后的测试旗舰店";
        List<JsonNode> updated = correctOrderInChat(session, renamed.get(2).path("orderDraftId").asText(),
                "商品是：" + name + "\n店铺名是：" + shop);
        assertThat(updated.get(0).path("delta").asText()).contains("尚未保存");
        JsonNode option = updated.get(1).path("confirmations").get(0);
        assertThat(option.path("label").asText()).isEqualTo("确认保存并同步库存");
        assertThat(previewField(option, "商品")).isEqualTo(name);
        assertThat(previewField(option, "店铺")).isEqualTo(shop);
        assertThat(previewField(option, "数量")).isEqualTo("2 kg");
        confirm(renameOption, session, 409);
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", name))
                .path("matchedCount").asInt()).isZero();

        JsonNode saved = confirm(option, session, 200);
        assertThat(saved.path("savedCount").asInt()).isOne();
        assertThat(saved.path("inventorySyncedCount").asInt()).isOne();
        JsonNode records = postJson("/api/tools/purchase-records/search", Map.of("keyword", name)).path("records");
        assertThat(records.size()).isOne();
        assertThat(records.get(0).path("shopName").asText()).isEqualTo(shop);
        submitDetails(updated.get(2).path("orderDraftId").asText(), "店铺：过期更改", session, 409);
    }

    private List<JsonNode> correctOrderInChat(MockHttpSession session, String draftId, String message) throws Exception {
        return chatEvents(mvc.perform(post("/api/assistant/chat/stream").session(session).contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(Map.of("orderDraftId", draftId, "message", message))))
                .andExpect(status().isOk()).andReturn());
    }

    @Test
    void shouldOfferSaveWithoutInventoryAfterScreenshotSyncRollsBack() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        LocalDate purchaseDate = today.minusDays(2);
        JsonNode products = objectMapper.readTree(mvc.perform(get("/api/inventory/products"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        long productId = StreamSupport.stream(products.spliterator(), false)
                .filter(product -> "猫粮".equals(product.path("normalized_name").asText()))
                .findFirst().orElseThrow().path("id").asLong();
        JsonNode inventory = postJson("/api/inventory", Map.of(
                "requestKey", "anchor-test-receipt", "normalizedProductId", productId, "quantity", 8.7, "unit", "kg"));
        postJson("/api/inventory/" + inventory.path("id").asLong() + "/set",
                Map.of("requestKey", "anchor-test-set", "quantity", 8.7, "unit", "kg"));

        MvcResult response = uploadScreenshot("库存基准前购买");
        JsonNode option = chatEvents(response).get(1).path("confirmations").get(0);
        assertThat(option.path("label").asText()).isEqualTo("确认保存并同步库存");
        MockHttpSession session = (MockHttpSession) response.getRequest().getSession(false);
        JsonNode failed = confirm(option, session, 400);
        assertThat(failed.path("error").asText()).contains("「猫粮」同步库存失败",
                "入库日期 " + purchaseDate + " 早于库存基准日 " + today, "确认保存且不同步库存", "购买记录和库存均未更新");
        JsonNode fallback = failed.path("saveWithoutInventory");
        assertThat(fallback.path("id").asText()).isNotBlank().isNotEqualTo(option.path("id").asText());
        assertThat(fallback.path("label").asText()).isEqualTo("确认保存且不同步库存");
        confirm(option, session, 409);
        confirm(fallback, new MockHttpSession(), 409);
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", "截图库存基准测试猫粮"))
                .path("matchedCount").asInt()).isZero();
        JsonNode saved = confirm(fallback, session, 200);
        assertThat(saved.path("savedCount").asInt()).isOne();
        assertThat(saved.path("inventorySyncedCount").asInt()).isZero();
        confirm(fallback, session, 409);
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", "截图库存基准测试猫粮"))
                .path("matchedCount").asInt()).isOne();
        assertThat(postJson("/api/inventory/lookup", Map.of("normalizedName", "猫粮"))
                .path("estimatedQuantity").decimalValue()).isEqualByComparingTo("8.7");
    }

    /** 模型拒绝图片时由原订单截图流程准备预览，使用单件含量乘购买件数。 */
    @Test
    void shouldFallbackWhenChatModelRejectsImage() throws Exception {
        String today = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        var candidate = new ParsedPurchaseCandidate("截图兜底测试猫粮", "500g", 100D, 0.5D, "kg",
                "jd", null, today, null, null, null, 0.95, List.of(), null, 4D);
        when(fallbackRecognition.parse(any())).thenReturn(new ParseOrderImageResult(
                true, null, "order_screenshot", 1, List.of(candidate), List.of(), "", "local"));
        List<JsonNode> events = chatEvents(uploadScreenshot("模拟模型拒绝图片"));
        assertThat(events.get(0).path("delta").asText()).isEqualTo("识别到 1 条待保存的购买记录，请核对后确认。");
        JsonNode option = events.get(1).path("confirmations").get(0);
        assertThat(previewField(option, "商品")).isEqualTo("截图兜底测试猫粮");
        assertThat(previewField(option, "平台")).isEqualTo("京东");
        assertThat(previewField(option, "规格")).isEqualTo("500g");
        assertThat(previewField(option, "数量")).isEqualTo("2 kg");

        var incomplete = new ParsedPurchaseCandidate("截图兜底测试猫粮", "500g", 100D, 0.5D, "kg",
                "jd", null, null, null, null, null, 0.95, List.of(), null, 4D);
        when(fallbackRecognition.parse(any())).thenReturn(new ParseOrderImageResult(
                true, null, "order_screenshot", 1, List.of(incomplete), List.of(), "", "local"));
        MvcResult draftResponse = uploadScreenshot("模拟模型拒绝图片");
        List<JsonNode> needsDate = chatEvents(draftResponse);
        assertThat(needsDate.get(0).path("delta").asText()).contains("购买日期");
        JsonNode completed = supplement(draftResponse, "购买日期：" + today).get(1).path("confirmations").get(0);
        assertThat(previewField(completed, "购买时间")).isEqualTo(today);
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", "截图兜底测试猫粮"))
                .path("matchedCount").asInt()).isZero();
    }

    /** 组合规格分项、实付与折算单价展示同一次试算口径。 */
    @Test
    void shouldShowOrderFieldsAndMixedPackCalculation() throws Exception {
        JsonNode option = chatEvents(uploadScreenshot("组合纸巾")).get(1).path("confirmations").get(0);
        assertThat(previewField(option, "归一化")).isEqualTo("纸巾");
        assertThat(previewField(option, "店铺")).isEqualTo("测试纸品店");
        assertThat(previewField(option, "平台")).isEqualTo("拼多多");
        assertThat(previewField(option, "规格")).isEqualTo("100抽10包和40抽8包");
        assertThat(previewField(option, "数量")).isEqualTo("100抽 × 10包 + 40抽 × 8包 = 1320 抽");
        assertThat(previewField(option, "折算单价")).isEqualTo("34.40 元 ÷ 1320 抽 ≈ 0.0260606 元/抽");
    }

    /**
     * 读取第一条购买预览中指定的展示字段。
     *
     * @param option 浏览器收到的确认选项
     * @param label 预览字段名
     * @return 对应字段的显示值
     */
    private String previewField(JsonNode option, String label) {
        return StreamSupport.stream(option.path("purchasePreviews").path(0).spliterator(), false)
                .filter(field -> label.equals(field.path("label").asText()))
                .findFirst().orElseThrow().path("value").asText();
    }

    /** 信息不全时页面只能收到补充说明，无法取得写入确认项。 */
    @Test
    void shouldAskForMissingScreenshotFieldsWithoutOfferingConfirmation() throws Exception {
        MvcResult draftResponse = uploadScreenshot("缺少日期");
        List<JsonNode> events = chatEvents(draftResponse);
        assertThat(events).hasSize(2);
        assertThat(events.get(0).path("delta").asText()).contains("第 1 件商品的购买日期", "直接在对话框回复")
                .doesNotContain("商品名称", "实付金额", "总数量", "计量单位");
        IMAGE_MODEL_REQUEST.set(null);
        String purchaseTime = LocalDate.now(ZoneId.of("Asia/Shanghai")) + " 09:30:00";
        JsonNode option = supplement(draftResponse, purchaseTime).get(1).path("confirmations").get(0);
        assertThat(previewField(option, "购买时间")).isEqualTo(purchaseTime);
        assertThat(previewField(option, "数量")).isEqualTo("2 L");
        assertThat(previewField(option, "实付总价")).isEqualTo("59.90 元");
        assertThat(IMAGE_MODEL_REQUEST.get()).isNull();
    }

    /** 未命中规则时拦截确认；用户给出启用的标准名称后生成可确认的预览。 */
    @Test
    void shouldAskForNormalizationBeforePreparingConfirmation() throws Exception {
        MvcResult draftResponse = uploadScreenshot("未匹配商品");
        List<JsonNode> events = chatEvents(draftResponse);
        assertThat(events).hasSize(2);
        assertThat(events.get(0).path("delta").asText()).contains("直接回复标准名称", "自定义名称")
                .doesNotContain("料酒", "请点击");

        JsonNode option = supplement(draftResponse, "猫粮").get(1).path("confirmations").get(0);
        assertThat(previewField(option, "归一化")).isEqualTo("猫粮");
        assertThat(previewField(option, "商品")).isEqualTo("截图指定归类测试商品");
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", "截图指定归类测试商品"))
                .path("matchedCount").asInt()).isZero();
        MockHttpSession session = (MockHttpSession) draftResponse.getRequest().getSession(false);
        assertThat(confirm(option, session, 200).path("inventorySyncedCount").asInt()).isOne();
    }

    /** 自定义名称可保存用于查记录和比价，且不会创建规则或库存。 */
    @Test
    void shouldSaveCustomScreenshotNameWithoutInventory() throws Exception {
        MvcResult draftResponse = uploadScreenshot("自定义料酒");
        MockHttpSession session = (MockHttpSession) draftResponse.getRequest().getSession(false);
        String draftId = chatEvents(draftResponse).get(1).path("orderDraftId").asText();
        submitDetails(draftId, "料酒", new MockHttpSession(), 409);
        JsonNode option = supplement(draftResponse, "料酒").get(1).path("confirmations").get(0);
        submitDetails(draftId, "料酒", session, 409);
        assertThat(option.path("label").asText()).isEqualTo("确认保存购买记录");
        assertThat(previewField(option, "归一化")).isEqualTo("料酒");
        assertThat(previewField(option, "库存")).contains("仅保存购买记录");
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", "料酒"))
                .path("matchedCount").asInt()).isZero();
        JsonNode saved = confirm(option, session, 200);
        assertThat(saved.path("savedCount").asInt()).isOne();
        assertThat(saved.path("inventorySyncedCount").asInt()).isZero();
        assertThat(postJson("/api/tools/purchase-records/search", Map.of("keyword", "料酒"))
                .path("matchedCount").asInt()).isOne();
        assertThat(postJson("/api/tools/compare-price", Map.of("productName", "料酒", "price", 9.90, "quantity", 1, "unit", "L"))
                .path("baseline").path("sampleSize").asInt()).isOne();
        mvc.perform(get("/api/dashboard/prices")).andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("料酒"));
        mvc.perform(get("/api/inventory/products")).andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("料酒"));
    }

    /** 同一订单可同时保存普通样本和规则库商品，只为后者同步库存。 */
    @Test
    void shouldSaveMixedScreenshotAndSyncOnlyTrackedProduct() throws Exception {
        MvcResult draftResponse = uploadScreenshot("混合归一化订单");
        MockHttpSession session = (MockHttpSession) draftResponse.getRequest().getSession(false);
        List<JsonNode> ready = supplement(draftResponse, "调味酱");
        String draftId = ready.get(2).path("orderDraftId").asText();
        List<JsonNode> revised = chatEvents(submitDetails(draftId, "第 2 件：\n店铺：第二件测试店铺", session, 200));
        JsonNode option = revised.get(1).path("confirmations").get(0);
        assertThat(option.path("purchasePreviews").size()).isEqualTo(2);
        assertThat(option.path("purchasePreviews").get(0).findValuesAsText("value")).doesNotContain("第二件测试店铺");
        assertThat(option.path("purchasePreviews").get(1).findValuesAsText("value")).contains("第二件测试店铺");
        assertThat(option.path("label").asText()).isEqualTo("确认保存并同步库存");
        JsonNode saved = confirm(option, session, 200);
        assertThat(saved.path("savedCount").asInt()).isEqualTo(2);
        assertThat(saved.path("inventorySyncedCount").asInt()).isOne();
        assertThat(postJson("/api/inventory/lookup", Map.of("normalizedName", "纸巾"))
                .path("estimatedQuantity").decimalValue()).isEqualByComparingTo("200");
    }

    /** @param response 草稿原响应 @param message 用户补充的文字 @return 补充后的逐行聊天事件 */
    private List<JsonNode> supplement(MvcResult response, String message) throws Exception {
        List<JsonNode> events = chatEvents(response);
        String id = events.get(events.size() - 1).path("orderDraftId").asText();
        assertThat(id).isNotBlank();
        return chatEvents(submitDetails(id, message, (MockHttpSession) response.getRequest().getSession(false), 200));
    }

    /** @param id 草稿标识 @param message 用户补充文字 @param session 浏览器会话 @param expectedStatus 期望状态 @return 原始响应 */
    private MvcResult submitDetails(String id, String message, MockHttpSession session, int expectedStatus) throws Exception {
        return mvc.perform(post("/api/assistant/chat/image/details").session(session).contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(Map.of("id", id, "message", message))))
                .andExpect(status().is(expectedStatus)).andReturn();
    }

    /**
     * 上传截图，并允许后续请求沿用响应中创建的浏览器会话。
     *
     * @param message 发送给模型的测试备注
     * @return 聊天事件与浏览器会话
     */
    private MvcResult uploadScreenshot(String message) throws Exception {
        return mvc.perform(post("/api/assistant/chat/image").contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(Map.of("message", message, "imageBase64", TEST_SCREENSHOT))))
                .andExpect(status().isOk()).andReturn();
    }

    /** @param message 测试用户提问 @return 聊天请求及流式响应 */
    private MvcResult ask(String message) throws Exception {
        return mvc.perform(post("/api/assistant/chat/stream").contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(Map.of("message", message))))
                .andExpect(status().isOk()).andReturn();
    }

    /** @param result 原始聊天响应 @return 依序读取的流式事件 */
    private List<JsonNode> chatEvents(MvcResult result) {
        return new String(result.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8)
                .lines().map(this::readJson).toList();
    }

    /**
     * 用指定的浏览器会话提交确认。
     *
     * @param option 带确认标识的页面选项
     * @param session 请求会话
     * @param expectedStatus 期望的 HTTP 状态
     * @return 实际 JSON 响应
     */
    private JsonNode confirm(JsonNode option, MockHttpSession session, int expectedStatus) throws Exception {
        byte[] response = mvc.perform(post("/api/assistant/tools/confirm").session(session)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(Map.of("id", option.path("id").asText()))))
                .andExpect(status().is(expectedStatus)).andReturn().getResponse().getContentAsByteArray();
        return objectMapper.readTree(response);
    }

    /** @return 模型最后一次请求中收到的工具结果 */
    private JsonNode latestToolOutput() {
        JsonNode messages = FOLLOW_UP_REQUEST.get().path("messages");
        return readJson(messages.get(messages.size() - 1).path("content").asText());
    }

    /**
     * 启动模拟模型，首轮发出分片工具调用，收到工具结果后发出两段文本。
     *
     * @return 已绑定本地随机端口的 HTTP 服务
     */
    private static HttpServer startModelServer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/chat/completions", exchange -> {
                try (exchange) {
                    JsonNode request = MODEL_JSON.readTree(exchange.getRequestBody());
                    JsonNode messages = request.path("messages");
                    JsonNode userContent = messages.get(1).path("content");
                    if (userContent.isArray()) {
                        IMAGE_MODEL_REQUEST.set(request);
                        String note = userContent.get(0).path("text").asText();
                        byte[] response = screenshotModelResponse(note).getBytes(StandardCharsets.UTF_8);
                        exchange.getResponseHeaders().set("Content-Type", "application/json");
                        exchange.sendResponseHeaders(note.startsWith("模拟模型拒绝图片") ? 400 : 200, response.length);
                        exchange.getResponseBody().write(response);
                        return;
                    }
                    boolean followUp = "tool".equals(messages.get(messages.size() - 1).path("role").asText());
                    (followUp ? FOLLOW_UP_REQUEST : FIRST_MODEL_REQUEST).set(request);
                    String body = followUp ? """
                            data: {"choices":[{"delta":{"content":"预计还能用 5 天。"}}]}

                            data: {"choices":[{"delta":{"content":"报价为 4.99 元/kg。"},"finish_reason":"stop"}]}

                            """ : """
                            data: {"choices":[{"delta":{"reasoning_content":"查询两项","tool_calls":[{"index":0,"id":"stock","function":{"name":"get_inventory","arguments":"{\\"normalizedName\\":"}},{"index":1,"id":"price","function":{"name":"compare_price","arguments":"{\\"productName\\":\\"猫砂\\",\\"price\\":49.9,"}},{"index":2,"id":"write","function":{"name":"record_purchase","arguments":"{"}}]}}]}

                            data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"\\"quantity\\":10,\\"unit\\":\\"kg\\"}"}},{"index":0,"function":{"arguments":"\\"猫砂\\"}"}}]},"finish_reason":"tool_calls"}]}

                            """;
                    String question = messages.get(1).path("content").asText();
                    byte[] bytes = namedScenario(question, followUp, body).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            return server;
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * 构造模拟视觉识别结果，覆盖组合规格、缺少日期和未匹配规则商品。
     *
     * @param note 测试随截图发送的说明
     * @return 非流式模型响应
     * @throws IOException 构造模拟 JSON 失败时抛出
     */
    private static String screenshotModelResponse(String note) throws IOException {
        if ("帮我比价，模拟商品页".equals(note)) {
            String content = MODEL_JSON.writeValueAsString(Map.of("quote", Map.of("productName", "植护这狗联名挂抽",
                    "sku", "12提×250抽", "quantity", 3000, "unit", "抽", "offerPrice", 20.7)));
            return MODEL_JSON.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
        }
        if (note.startsWith("请判断图片是商品报价") || "模糊报价图".equals(note)) {
            String content = MODEL_JSON.writeValueAsString(Map.of("notPaidOrder", true, "records", List.of(),
                    "quote", Map.of("productName", "植护联名款", "sku", "12提×250抽 挂抽测试纸巾",
                            "quantity", 3000, "unit", "抽", "checkoutPrice", 32.16, "offerPrice", 20.7,
                            "priceAmbiguous", "模糊报价图".equals(note))));
            return MODEL_JSON.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
        }
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));
        String date = "缺少日期".equals(note) ? "" : today.toString();
        boolean unknownProduct = note.startsWith("未匹配商品");
        Map<String, ?> record = "组合纸巾".equals(note)
                ? Map.of("productName", "截图测试抽纸", "price", 34.4, "quantity", 1320, "unit", "抽",
                        "purchaseDate", date, "sku", "100抽10包和40抽8包", "shopName", "测试纸品店", "platform", "pdd")
                : Map.of("productName", unknownProduct ? "截图指定归类测试商品" : "截图回归测试洗衣液",
                        "price", 59.9, "quantity", 2, "unit", unknownProduct ? "kg" : "升", "purchaseDate", date);
        if ("自定义料酒".equals(note) || "混合归一化订单".equals(note)) {
            record = Map.of("productName", "截图识别测试调味品", "price", 6.84, "quantity", 1.28, "unit", "L",
                    "purchaseDate", date, "platform", "pdd");
        }
        if ("库存基准前购买".equals(note)) {
            record = Map.of("productName", "截图库存基准测试猫粮", "price", 100, "quantity", 2, "unit", "kg",
                    "purchaseDate", today.minusDays(2).toString(), "platform", "tmall");
        }
        if ("更正已识别订单测试".equals(note)) {
            record = Map.of("productName", "更正前的截图猫粮商品", "price", 98, "quantity", 2, "unit", "kg",
                    "purchaseDate", date, "platform", "tmall", "shopName", "更正前的测试店铺");
        }
        List<Map<String, ?>> records = "混合归一化订单".equals(note)
                ? List.of(record, Map.of("productName", "混合截图测试纸巾", "price", 9.9, "quantity", 200,
                        "unit", "抽", "purchaseDate", date))
                : List.of(record);
        String content = MODEL_JSON.writeValueAsString(Map.of("records", records, "unconfirmedCount", 0));
        return MODEL_JSON.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
    }

    /**
     * 为检索、录入、导入和报告分别模拟一个工具请求。
     *
     * @param question 测试问题
     * @param followUp 模型是否已收到工具结果
     * @param fallback 库存和比价的分片模拟响应
     * @return 当前请求对应的 SSE 正文
     * @throws IOException 合成 SSE JSON 编码失败时抛出
     */
    private static String namedScenario(String question, boolean followUp, String fallback) throws IOException {
        String tool = switch (question) {
            case "我买过几次鲜朗猫粮？" -> "search_purchase_records";
            case "记一笔测试购买" -> "record_purchase";
            case "导入测试文件" -> "import_file";
            case "生成 2026 年 5 月测试报告" -> "generate_report";
            default -> "";
        };
        if (tool.isEmpty()) {
            return fallback;
        }
        if (followUp) {
            String text = "search_purchase_records".equals(tool) ? "找到 2 条。" : "已处理请求，请查看结果。";
            return "data: " + MODEL_JSON.writeValueAsString(Map.of("choices",
                    List.of(Map.of("delta", Map.of("content", text), "finish_reason", "stop")))) + "\n\n";
        }
        Map<String, ?> arguments = switch (tool) {
            case "search_purchase_records" -> Map.of("keyword", "鲜朗", "productKeyword", "猫粮", "limit", 1);
            case "record_purchase" -> Map.of("dryRun", false, "records",
                    List.of(Map.of("productName", "测试专用混合猫砂", "quantity", 10, "unit", "公斤", "price", 80)));
            case "import_file" -> Map.of("filePath", "examples/sample_orders.csv");
            default -> Map.of("month", "2026-05");
        };
        Map<String, Object> toolCall = Map.of("index", 0, "id", tool,
                "function", Map.of("name", tool, "arguments", MODEL_JSON.writeValueAsString(arguments)));
        return "data: " + MODEL_JSON.writeValueAsString(Map.of("choices",
                List.of(Map.of("delta", Map.of("tool_calls", List.of(toolCall)), "finish_reason", "tool_calls"))))
                + "\n\n";
    }

    /**
     * 向完整 Spring 应用提交 JSON，并读取成功响应。
     *
     * @param route REST 路径
     * @param arguments 请求字段
     * @return JSON 响应
     * @throws Exception MVC 调用或解码失败时抛出
     */
    private JsonNode postJson(String route, Map<String, ?> arguments) throws Exception {
        return objectMapper.readTree(mvc.perform(post(route).contentType("application/json")
                        .content(objectMapper.writeValueAsBytes(arguments)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    /**
     * 解码一行模型协议或 REST 响应 JSON，用于断言。
     *
     * @param value 已接收的 JSON 字符串
     * @return 解析后的 JSON
     */
    private JsonNode readJson(String value) {
        try {
            return objectMapper.readTree(value);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
