package com.jtxw.familyagent.infrastructure.llm;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 17:32:01
 * @Description: OpenAI-compatible 基础设施适配器，负责对话、流式文本和函数调用的协议转换
 */
public class OpenAiCompatibleLlmClient implements LlmClient {
    /**
     * OpenAI-compatible Chat Completions endpoint 路径。
     */
    private static final String CHAT_COMPLETIONS_PATH = "/chat/completions";
    /**
     * 供应商标识。
     */
    private static final String PROVIDER = "openai-compatible";
    /**
     * 未配置有效超时时使用的默认秒数。
     */
    private static final int DEFAULT_TIMEOUT_SECONDS = 60;

    /** 供应商用于标记流式响应已正常结束的 SSE 数据值。 */
    private static final String STREAM_DONE = "[DONE]";

    /** 允许模型在单轮回复中请求的工具调用数量上限，从零索引。 */
    private static final int MAX_TOOL_CALLS_PER_TURN = 8;

    /** 单个工具调用接收的参数字符串上限，单位为 UTF-16 字符。 */
    private static final int MAX_TOOL_ARGUMENT_LENGTH = 8192;

    /**
     * 不包含业务配置的供应商连接设置。
     */
    private final OpenAiCompatibleLlmClientSettings settings;
    /**
     * JSON 请求构造和响应解析器。
     */
    private final ObjectMapper objectMapper;
    /**
     * LLM debug dump 写入器，关闭时不会创建目录或写文件。
     */
    private final LlmDebugLogger debugLogger;

    /**
     * 创建 OpenAI-compatible 通用供应商适配器，使用指定连接设置和 JSON 解析器。
     *
     * @param settings     供应商连接设置
     * @param objectMapper JSON 请求构造和响应解析器
     */
    public OpenAiCompatibleLlmClient(OpenAiCompatibleLlmClientSettings settings, ObjectMapper objectMapper) {
        this(settings, objectMapper, LlmDebugLogger.disabled(objectMapper));
    }

    /**
     * 创建 OpenAI-compatible 通用供应商适配器，使用指定连接设置、JSON 解析器和 debug 写入器。
     *
     * @param settings     供应商连接设置
     * @param objectMapper JSON 请求构造和响应解析器
     * @param debugLogger  LLM debug dump 写入器
     */
    public OpenAiCompatibleLlmClient(OpenAiCompatibleLlmClientSettings settings, ObjectMapper objectMapper,
                                     LlmDebugLogger debugLogger) {
        this.settings = settings;
        this.objectMapper = objectMapper;
        this.debugLogger = debugLogger;
    }

    /**
     * 将通用聊天请求转换为 OpenAI-compatible 协议并返回首个文本消息。
     *
     * @param request 供应商无关的聊天请求
     * @return 首个消息文本、实际模型、调用耗时和可选 token 用量
     */
    @Override
    public LlmResponse chat(LlmRequest request) {
        validate(request);
        String requestJson = buildRequestJson(request, false, List.of(), List.of());
        long startNanos = System.nanoTime();
        try {
            String responseJson = execute(requestJson);
            long durationMillis = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
            LlmResponse response = parseResponse(responseJson, request.model(), durationMillis);
            debugLogger.logSuccess(request, response);
            return response;
        } catch (RuntimeException exception) {
            long durationMillis = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
            debugLogger.logFailure(request, exception, durationMillis);
            throw exception;
        }
    }

    /** 流式调用逐段读取供应商 SSE，只交付可见回复文本。 */
    @Override
    public void streamChat(LlmRequest request, Consumer<String> onDelta) {
        streamTurn(request, List.of(), List.of(), onDelta);
    }

    @Override
    public LlmTool.Turn streamTurn(LlmRequest request, List<LlmTool> tools, List<LlmTool.Exchange> exchanges,
                                  Consumer<String> onDelta) {
        validate(request);
        String requestJson = buildRequestJson(request, true, tools, exchanges);
        try {
            return prepareRequest(requestJson, MediaType.TEXT_EVENT_STREAM).exchange((httpRequest, httpResponse) -> {
                if (!httpResponse.getStatusCode().is2xxSuccessful()) {
                    throw new LlmException("LLM HTTP 响应异常：" + httpResponse.getStatusCode().value());
                }
                return readStream(httpResponse.getBody(), !tools.isEmpty(), onDelta);
            });
        } catch (LlmException | UncheckedIOException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new LlmException("LLM 流式请求失败：" + rootExceptionName(exception));
        }
    }

    /**
     * 按 SSE 事件边界读取正文和工具调用，结束后才将拼接完成的工具调用交还应用层。
     *
     * @param body 供应商的 UTF-8 事件流，非空
     * @param allowTools 此轮是否声明了可用工具
     * @param onDelta 按到达顺序接收正文的回调
     * @return 结束的模型消息，包含可见文本或完整工具调用
     * @throws IOException 读取事件流或解析事件 JSON 失败时抛出
     * @throws LlmException 上游返回错误、提前关闭或未生成正文时抛出
     */
    private LlmTool.Turn readStream(InputStream body, boolean allowTools, Consumer<String> onDelta) throws IOException {
        boolean finished = false;
        String finishReason = null;
        StringBuilder content = new StringBuilder();
        StringBuilder reasoningContent = new StringBuilder();
        Map<Integer, ToolCallFragments> callsByIndex = new TreeMap<>();
        StringBuilder eventData = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            while (!finished) {
                String line = reader.readLine();
                if (line != null && !line.isEmpty()) {
                    if (line.startsWith("data:")) {
                        if (!eventData.isEmpty()) {
                            eventData.append('\n');
                        }
                        String payload = line.substring("data:".length());
                        eventData.append(payload.startsWith(" ") ? payload.substring(1) : payload);
                    }
                    continue;
                }
                if (!eventData.isEmpty()) {
                    String payload = eventData.toString().trim();
                    eventData.setLength(0);
                    if (STREAM_DONE.equals(payload)) {
                        finished = true;
                    } else if (!payload.isEmpty()) {
                        JsonNode event = objectMapper.readTree(payload);
                        if (event.hasNonNull("error")) {
                            throw new LlmException("LLM 流式响应返回错误");
                        }
                        JsonNode choice = event.path("choices").path(0);
                        JsonNode delta = choice.path("delta");
                        if (allowTools) {
                            // 部分供应商要求在同一对话轮继续调用模型时回传之前的推理字段。
                            appendText(reasoningContent, delta.path("reasoning_content"));
                            for (JsonNode toolChunk : delta.path("tool_calls")) {
                                appendToolChunk(callsByIndex, toolChunk);
                            }
                        }
                        String text = delta.path("content").textValue();
                        if (text != null && !text.isEmpty()) {
                            content.append(text);
                            if (callsByIndex.isEmpty()) {
                                onDelta.accept(text);
                            }
                        }
                        finishReason = choice.path("finish_reason").textValue();
                        finished = finishReason != null;
                    }
                }
                if (line == null) {
                    break;
                }
            }
        }
        if (!finished || (allowTools && "length".equals(finishReason))) {
            throw new LlmException("LLM 流式响应提前结束");
        }
        List<LlmTool.Call> calls = callsByIndex.values().stream().map(ToolCallFragments::toCall).toList();
        if (calls.isEmpty() && "tool_calls".equals(finishReason)) {
            throw new LlmException("LLM 流式响应缺少工具调用");
        }
        if (calls.isEmpty() && content.toString().isBlank()) {
            throw new LlmException("LLM 流式响应正文为空");
        }
        return new LlmTool.Turn(content.toString(), reasoningContent.toString(), calls);
    }

    /**
     * 拼接 SSE 中交错发送的函数名、调用 ID 和 JSON 参数。
     *
     * @param callsByIndex 按工具调用索引排列的暂存数据
     * @param chunk 单个调用的增量片段
     * @throws LlmException 调用索引无效或入参超过上限时抛出
     */
    private void appendToolChunk(Map<Integer, ToolCallFragments> callsByIndex, JsonNode chunk) {
        JsonNode indexNode = chunk.path("index");
        int index = indexNode.asInt(-1);
        if (!indexNode.isIntegralNumber() || !indexNode.canConvertToInt() || index < 0 || index >= MAX_TOOL_CALLS_PER_TURN) {
            throw new LlmException("LLM 工具调用索引无效或超过数量上限");
        }
        ToolCallFragments fragments = callsByIndex.computeIfAbsent(index, key -> new ToolCallFragments());
        JsonNode function = chunk.path("function");
        appendText(fragments.id, chunk.path("id"));
        appendText(fragments.name, function.path("name"));
        appendText(fragments.arguments, function.path("arguments"));
        if (fragments.arguments.length() > MAX_TOOL_ARGUMENT_LENGTH) {
            throw new LlmException("LLM 工具参数超过长度上限");
        }
    }

    /**
     * 将当前 SSE 片段中实际提供的字符串追加到缓冲区。
     *
     * @param destination 当前文本缓冲区
     * @param fragment 文本 JSON 节点，允许缺失或为 null
     */
    private static void appendText(StringBuilder destination, JsonNode fragment) {
        if (fragment.isTextual()) {
            destination.append(fragment.textValue());
        }
    }

    /**
     * 校验连接设置和通用请求必填字段，错误信息不回显实际配置值。
     */
    private void validate(LlmRequest request) {
        if (settings == null) {
            throw new LlmException("LLM 连接设置未配置");
        }
        requireText(settings.baseUrl(), "LLM base-url 未配置");
        requireText(settings.apiKey(), "LLM api-key 未配置");
        if (request == null) {
            throw new LlmException("LLM 请求不能为空");
        }
        requireText(request.model(), "LLM model 未配置");
        requireText(request.userPrompt(), "LLM userPrompt 不能为空");
    }

    /**
     * 构造 OpenAI-compatible 请求，历史问答按原有角色写入，有图片时使用多模态消息。
     *
     * @param request 通用聊天请求
     * @param streaming 是否请求供应商逐段生成回复
     * @param tools 模型可以选择的工具，可为空
     * @param exchanges 已执行的工具往返，按出现顺序追加到当前问题后
     * @return JSON 请求体，不应写入日志或异常
     */
    private String buildRequestJson(LlmRequest request, boolean streaming, List<LlmTool> tools,
                                    List<LlmTool.Exchange> exchanges) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("model", request.model().trim());
        if (streaming) {
            root.put("stream", true);
        }
        root.put("temperature", request.temperature() == null ? 0D : request.temperature());
        if (request.maxTokens() != null) {
            root.put("max_tokens", request.maxTokens());
        }
        if (!tools.isEmpty()) {
            ArrayNode functions = root.putArray("tools");
            for (LlmTool tool : tools) {
                functions.addObject().put("type", "function").putObject("function")
                        .put("name", tool.name()).put("description", tool.description())
                        .set("parameters", objectMapper.valueToTree(tool.inputSchema()));
            }
        }
        ArrayNode messages = root.putArray("messages");
        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            messages.addObject().put("role", "system").put("content", request.systemPrompt());
        }
        for (LlmRequest.ChatTurn turn : request.history()) {
            messages.addObject().put("role", "user").put("content", turn.question());
            messages.addObject().put("role", "assistant").put("content", turn.answer());
        }
        ObjectNode userMessage = messages.addObject().put("role", "user");
        if (request.images().isEmpty()) {
            userMessage.put("content", request.userPrompt());
        } else {
            ArrayNode content = userMessage.putArray("content");
            content.addObject().put("type", "text").put("text", request.userPrompt());
            for (LlmImageInput image : request.images()) {
                content.addObject().put("type", "image_url").putObject("image_url")
                        .put("url", dataUrl(image));
            }
        }
        exchanges.forEach(exchange -> appendToolMessages(messages, exchange));
        try {
            return objectMapper.writeValueAsString(root);
        } catch (IOException exception) {
            throw new LlmException("无法构造 LLM 请求 JSON");
        }
    }

    /**
     * 将上一轮助手的函数调用和关联结果追加到下一次模型请求。
     *
     * @param messages 发送给 Chat Completions API 的消息列表
     * @param exchange 已执行且含一一对应结果的工具调用轮次
     */
    private void appendToolMessages(ArrayNode messages, LlmTool.Exchange exchange) {
        LlmTool.Turn turn = exchange.turn();
        ObjectNode assistant = messages.addObject().put("role", "assistant").put("content", turn.content());
        if (!turn.reasoningContent().isEmpty()) {
            assistant.put("reasoning_content", turn.reasoningContent());
        }
        ArrayNode toolCalls = assistant.putArray("tool_calls");
        for (int index = 0; index < turn.calls().size(); index++) {
            LlmTool.Call call = turn.calls().get(index);
            toolCalls.addObject().put("id", call.id()).put("type", "function").putObject("function")
                    .put("name", call.name()).put("arguments", replayToolArguments(call.arguments()));
            messages.addObject().put("role", "tool").put("tool_call_id", call.id())
                    .put("content", exchange.outputs().get(index));
        }
    }

    /**
     * 回放工具请求时确保参数是合法 JSON 对象。原始非法参数仍由工具层拒绝，
     * 模型会收到参数错误，后续请求可用合法占位对象关联该错误并重新调用。
     *
     * @param arguments 模型原始工具参数
     * @return 合法的原始参数或用于回放的空对象
     */
    private String replayToolArguments(String arguments) {
        try {
            JsonNode parameters = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(arguments);
            return parameters != null && parameters.isObject() ? arguments : "{}";
        } catch (IOException exception) {
            return "{}";
        }
    }

    /**
     * 调用 Chat Completions，仅在错误信息中保留 HTTP 状态或根异常类型。
     *
     * @param requestJson JSON 请求体，不记录、不回显
     * @return 非空 HTTP 响应正文
     */
    private String execute(String requestJson) {
        try {
            return prepareRequest(requestJson, MediaType.APPLICATION_JSON)
                    .exchange((httpRequest, httpResponse) -> {
                        byte[] responseBytes = httpResponse.getBody().readAllBytes();
                        if (!httpResponse.getStatusCode().is2xxSuccessful()) {
                            throw new LlmException("LLM HTTP 响应异常：" + httpResponse.getStatusCode().value());
                        }
                        String responseText = new String(responseBytes, StandardCharsets.UTF_8);
                        if (responseText.isBlank()) {
                            throw new LlmException("LLM 返回空响应");
                        }
                        return responseText;
                    });
        } catch (LlmException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new LlmException("LLM 请求失败：" + rootExceptionName(exception));
        }
    }

    /**
     * 为同步或流式对话组装带有相同鉴权和超时设置的 HTTP 请求。
     *
     * @param requestJson 请求 JSON，非空且不写入日志
     * @param responseType 预期响应类型
     * @return 可直接发送的请求，构建时不发起网络调用
     */
    private RestClient.RequestBodySpec prepareRequest(String requestJson, MediaType responseType) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        int timeoutSeconds = settings.timeoutSeconds() > 0
                ? settings.timeoutSeconds() : DEFAULT_TIMEOUT_SECONDS;
        requestFactory.setConnectTimeout(Duration.ofSeconds(timeoutSeconds));
        requestFactory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));
        return RestClient.builder().requestFactory(requestFactory).build().post()
                .uri(endpointUrl())
                .contentType(MediaType.APPLICATION_JSON)
                .accept(responseType)
                .header("Authorization", "Bearer " + settings.apiKey())
                .body(requestJson);
    }

    /**
     * 解析 OpenAI-compatible 外层响应，不解释消息文本的业务含义。
     *
     * @param responseJson   HTTP 响应正文
     * @param requestModel   请求模型名称，响应缺失 model 时作为兜底
     * @param durationMillis 请求耗时，单位毫秒
     * @return 通用 LLM 响应
     */
    private LlmResponse parseResponse(String responseJson, String requestModel, long durationMillis) {
        final JsonNode root;
        try {
            root = objectMapper.readTree(responseJson);
        } catch (IOException exception) {
            throw new LlmException("LLM HTTP 响应不是有效 JSON");
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            throw new LlmException("LLM 响应 choices 为空");
        }
        JsonNode content = choices.get(0).path("message").path("content");
        if (!content.isTextual() || content.asText().isBlank()) {
            throw new LlmException("LLM 响应 content 为空");
        }
        JsonNode usage = root.path("usage");
        Integer promptTokens = integerOrNull(usage.path("prompt_tokens"));
        Integer completionTokens = integerOrNull(usage.path("completion_tokens"));
        String responseModel = root.path("model").isTextual() && !root.path("model").asText().isBlank()
                ? root.path("model").asText() : requestModel;
        return new LlmResponse(content.asText(), PROVIDER, responseModel, durationMillis,
                promptTokens, completionTokens);
    }

    /**
     * 将单张图片转换为 OpenAI-compatible data URL，仅在内存请求构造期间使用。
     *
     * @param image 通用图片输入
     * @return 包含 MIME 类型和 Base64 内容的 data URL
     */
    private String dataUrl(LlmImageInput image) {
        requireText(image.mimeType(), "LLM 图片 MIME 类型不能为空");
        return "data:" + image.mimeType() + ";base64,"
                + Base64.getEncoder().encodeToString(image.content());
    }

    /**
     * 拼接规范化基础地址和 Chat Completions endpoint 路径。
     *
     * @return 规范化基础地址后拼接的 Chat Completions endpoint
     */
    private String endpointUrl() {
        String baseUrl = settings.baseUrl().trim();
        return (baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl)
                + CHAT_COMPLETIONS_PATH;
    }

    /**
     * 从 JSON 节点提取整数值，非整数类型时返回空。
     */
    private Integer integerOrNull(JsonNode value) {
        return value.isIntegralNumber() ? value.intValue() : null;
    }

    /**
     * 校验配置值非空且非空白，不满足时抛出安全异常。
     */
    private void requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new LlmException(message);
        }
    }

    /**
     * 获取异常链根因的简单类名，用于安全错误信息中标识底层异常类型。
     */
    private String rootExceptionName(RuntimeException exception) {
        Throwable rootCause = exception;
        while (rootCause.getCause() != null) {
            rootCause = rootCause.getCause();
        }
        return rootCause.getClass().getSimpleName();
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/20 17:21:29
     * @Description: 暂存单个工具调用的流式字段，在模型轮次结束后合并为完整调用
     */
    private static final class ToolCallFragments {
        /** 模型生成的调用标识，所有增量拼接后必须非空。 */
        private final StringBuilder id = new StringBuilder();
        /** 模型选择的工具名称，所有增量拼接后必须非空。 */
        private final StringBuilder name = new StringBuilder();
        /** 模型生成的入参，拼接后由工具适配器验证 JSON 格式。 */
        private final StringBuilder arguments = new StringBuilder();

        /**
         * 生成可执行的工具调用。
         *
         * @return 工具调用标识、名称和原始 JSON 参数
         * @throws LlmException 缺少可关联的标识或工具名时抛出
         */
        private LlmTool.Call toCall() {
            if (id.toString().isBlank() || name.toString().isBlank()) {
                throw new LlmException("LLM 工具调用缺少标识或工具名");
            }
            return new LlmTool.Call(id.toString(), name.toString(), arguments.toString());
        }
    }
}
