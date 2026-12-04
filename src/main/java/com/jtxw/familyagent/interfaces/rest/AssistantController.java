package com.jtxw.familyagent.interfaces.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.jtxw.familyagent.application.AssistantApplicationService;
import com.jtxw.familyagent.application.AssistantScreenshotService;
import com.jtxw.familyagent.application.AssistantToolGateway;
import com.jtxw.familyagent.infrastructure.llm.LlmException;
import com.jtxw.familyagent.infrastructure.llm.LlmRequest;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * @Author: jtxw
 * @Date: 2026/11/21 05:54:03
 * @Description: 网页聊天 REST 入口，负责对话流式事件及浏览器会话中的工具确认
 */
@RestController
public class AssistantController {
    /** 网页聊天日志记录器，仅记录模型异常摘要。 */
    private static final Logger LOGGER = LoggerFactory.getLogger(AssistantController.class);

    /** 每条用户消息上限，单位为字符，包含历史问题。 */
    private static final int MAX_QUESTION_LENGTH = 2000;

    /** 每条回传历史回复的上限，单位为字符。 */
    private static final int MAX_HISTORY_ANSWER_LENGTH = 4000;

    /** 单次请求允许附带的完整历史问答轮数上限。 */
    private static final int MAX_HISTORY_TURNS = 4;

    /** 约 10 MiB 图片编码后的长度上限，单位字符，包含 data URL 头。 */
    private static final int MAX_IMAGE_DATA_LENGTH = 14_000_050;

    /** 模型配置缺失时返回给网页的提示，固定且不含实际配置值。 */
    private static final String MODEL_NOT_CONFIGURED = "聊天模型尚未配置，请在服务端设置模型地址、名称和 API Key。";

    /** 模型调用失败时统一返回给网页的提示，固定且不含供应商响应正文。 */
    private static final String MODEL_ERROR = "聊天模型暂时无法回复，请稍后重试。";

    /** 网页聊天应用服务，非空。 */
    private final AssistantApplicationService assistant;

    /** 网页订单截图的识别预览及确认入库用例，非空。 */
    private final AssistantScreenshotService screenshots;

    /** 用于读取工具执行的结构化结果。 */
    private final ObjectMapper objectMapper;

    /** 将流式事件编码为单行 UTF-8 JSON 的序列化器，非空。 */
    private final ObjectWriter eventWriter;

    /**
     * 注入对话应用服务。
     *
     * @param assistant 对话应用服务
     * @param screenshots 聊天截图处理用例
     * @param objectMapper 流式事件序列化器
     */
    public AssistantController(AssistantApplicationService assistant, AssistantScreenshotService screenshots,
                               ObjectMapper objectMapper) {
        this.assistant = assistant;
        this.screenshots = screenshots;
        this.objectMapper = objectMapper;
        this.eventWriter = objectMapper.writer().without(SerializationFeature.INDENT_OUTPUT);
    }

    /** 仅公开网页预设问题，不接受外部指定的资源路径。 */
    @GetMapping(value = "/api/assistant/prompt-presets", produces = MediaType.APPLICATION_JSON_VALUE)
    public ClassPathResource promptPresets() {
        return new ClassPathResource("prompts/public/v1/presets.json");
    }

    /**
     * 提交一条聊天消息。服务会向所配置的模型发送当前消息和近期上下文。
     *
     * @param request 当前消息及可选历史轮次
     * @param session 保存该会话待确认操作的浏览器会话
     * @return 模型回复及可选确认列表，尚未配置模型时返回 503
     * @throws LlmException 配置的模型服务不可用或返回无效内容时抛出
     */
    @PostMapping("/api/assistant/chat")
    public ResponseEntity<Map<String, ?>> chat(@Valid @RequestBody ChatRequest request, HttpSession session) {
        if (!assistant.isConfigured()) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", MODEL_NOT_CONFIGURED));
        }
        List<AssistantToolGateway.Confirmation> pending = new ArrayList<>();
        String answer = assistant.chat(request.message().trim(), history(request), pending::add);
        return ResponseEntity.ok(pending.isEmpty() ? Map.of("answer", answer)
                : Map.of("answer", answer, "confirmations", AssistantChatConfirmations.publish(session, pending)));
    }

    /**
     * 接收聊天消息并立即刷新每个回复片段；正常结束时发送完成事件。
     *
     * @param request 当前消息及可选历史轮次
     * @param session 浏览器会话，进入流式处理前建立
     * @param response 当前 HTTP 响应，向客户端写入 UTF-8 逐行 JSON；模型未配置时返回 503
     * @throws IOException 无法打开 HTTP 响应流时抛出
     */
    @PostMapping("/api/assistant/chat/stream")
    public void streamChat(@Valid @RequestBody ChatRequest request, HttpSession session, HttpServletResponse response)
            throws IOException {
        if (request.orderDraftId() != null && screenshots.isOrderCorrection(request.message())) {
            supplementImage(new OrderDetailsRequest(request.orderDraftId(), request.message()), session, response);
            return;
        }
        ServletOutputStream output = response.getOutputStream();
        if (!assistant.isConfigured()) {
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            writeEvent(output, Map.of("error", MODEL_NOT_CONFIGURED));
            return;
        }
        prepareStream(response);
        try {
            try {
                List<AssistantToolGateway.Confirmation> pending = new ArrayList<>();
                assistant.streamChat(request.message().trim(), history(request),
                        delta -> writeEvent(output, Map.of("delta", delta)), pending::add);
                if (!pending.isEmpty()) {
                    writeEvent(output, Map.of("confirmations", AssistantChatConfirmations.publish(session, pending)));
                }
                writeEvent(output, Map.of("done", true));
            } catch (LlmException exception) {
                LOGGER.warn("网页聊天流式模型调用失败，reason={}", exception.getMessage());
                writeEvent(output, Map.of("error", MODEL_ERROR));
            }
        } catch (UncheckedIOException exception) {
            // 浏览器关闭连接后停止转发，模型响应由客户端适配器关闭。
            LOGGER.debug("网页聊天响应流已关闭，cause={}", exception.getCause().getClass().getSimpleName());
        }
    }

    /**
     * 识别聊天附件并展示比价结果或购买预览。
     *
     * @param request 截图及可选用户说明
     * @param session 将待确认命令绑定到当前浏览器会话
     * @param response 预览、确认选项和补充信息状态的 HTTP 响应
     * @throws IOException HTTP 响应无法写入时抛出
     */
    @PostMapping("/api/assistant/chat/image")
    public void imageChat(@Valid @RequestBody ImageChatRequest request, HttpSession session,
                          HttpServletResponse response) throws IOException {
        AssistantScreenshotService.Preview preview;
        try {
            preview = screenshots.preview(request.imageBase64(), request.message());
        } catch (IllegalArgumentException exception) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            writeEvent(response.getOutputStream(), Map.of("error", "请上传大小合规的 PNG、JPEG 或 WebP 截图。"));
            return;
        }
        writeScreenshotReply(session, response, preview);
    }

    /**
     * 用文字补充当前会话的订单草稿，直接进入试算或下一轮追问。
     *
     * @param request 草稿标识和用户补充文字，非空
     * @param session 当前浏览器会话
     * @param response 逐行输出预览，草稿过期返回 409
     * @throws IOException HTTP 响应无法写入时抛出
     */
    @PostMapping("/api/assistant/chat/image/details")
    public void supplementImage(@Valid @RequestBody OrderDetailsRequest request, HttpSession session,
                                HttpServletResponse response) throws IOException {
        AssistantScreenshotService.Draft draft = AssistantChatConfirmations.takeDraft(session, request.id());
        if (draft == null) {
            response.setStatus(HttpStatus.CONFLICT.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            writeEvent(response.getOutputStream(), Map.of("error", "订单草稿已过期或已更新，请重新上传截图。"));
            return;
        }
        writeScreenshotReply(session, response, screenshots.supplement(draft, request.message().strip()));
    }

    /**
     * 写入截图回复及可选的确认选项或待补充草稿标识。
     *
     * @param session 绑定草稿和确认项的浏览器会话
     * @param response 逐行 JSON 响应
     * @param preview 应用服务返回的截图回复
     * @throws IOException HTTP 响应无法写入时抛出
     */
    private void writeScreenshotReply(HttpSession session, HttpServletResponse response,
                                      AssistantScreenshotService.Preview preview) throws IOException {
        UUID draftId = AssistantChatConfirmations.publishOrder(session, preview.draft(), preview.confirmation());
        prepareStream(response);
        ServletOutputStream output = response.getOutputStream();
        writeEvent(output, Map.of("delta", preview.summary()));
        if (preview.confirmation() != null) {
            writeEvent(output, Map.of("confirmations",
                    List.of(AssistantChatConfirmations.option(draftId, preview.confirmation()))));
        }
        writeEvent(output, draftId == null ? Map.of("done", true) : Map.of("done", true, "orderDraftId", draftId));
    }

    /**
     * 设置普通聊天和截图回复共用的逐行事件响应格式。
     *
     * @param response 当前 HTTP 响应
     */
    private void prepareStream(HttpServletResponse response) {
        response.setContentType(MediaType.APPLICATION_NDJSON_VALUE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
    }

    /**
     * 执行用户在当前会话中一次性确认的导入或录入操作。
     *
     * @param request 服务端生成的确认 ID，不接收客户端提供的工具参数
     * @param session 保存操作的浏览器会话
     * @return 工具执行结果；ID 不可用时返回 409，业务执行失败时返回 400
     * @throws IOException 工具结果无法读取时抛出
     */
    @PostMapping("/api/assistant/tools/confirm")
    public ResponseEntity<JsonNode> confirm(@Valid @RequestBody ConfirmRequest request, HttpSession session)
            throws IOException {
        AssistantToolGateway.Confirmation confirmation = AssistantChatConfirmations.take(session, request.id());
        if (confirmation == null) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(objectMapper.createObjectNode().put("error", "操作已确认或失效，请在聊天中重新发起。"));
        }
        JsonNode result;
        if (confirmation.inventoryCommand() == null) {
            result = objectMapper.readTree(assistant.confirm(confirmation));
        } else {
            var saved = screenshots.save(confirmation.inventoryCommand(), confirmation.inventoryNames());
            if (saved.inventorySyncFailed()) {
                var purchaseOnly = new AssistantToolGateway.Confirmation(null, "确认保存且不同步库存", "",
                        confirmation.inventoryCommand(), Set.of(), List.of());
                var option = AssistantChatConfirmations.publish(session, List.of(purchaseOnly)).get(0);
                saved.body().putObject("saveWithoutInventory").put("id", option.id().toString()).put("label", option.label());
            }
            result = saved.body();
        }
        return ResponseEntity.status(result.hasNonNull("error") ? HttpStatus.BAD_REQUEST : HttpStatus.OK).body(result);
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/20 17:32:01
     * @Description: 浏览器发来的确认请求，使用当前会话中的一次性 ID
     * @param id 匹配待确认操作的标识，不能为空
     */
    public record ConfirmRequest(@NotNull UUID id) {
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/20 20:23:47
     * @Description: 聊天截图输入，包含商品或订单截图和可选说明
     * @param message 可选说明，例如用户明确提供的购买日期
     * @param imageBase64 当前截图的 data URL，非空且大小受限
     */
    public record ImageChatRequest(@Size(max = MAX_QUESTION_LENGTH) String message,
                                   @NotBlank @Size(max = MAX_IMAGE_DATA_LENGTH) String imageBase64) {
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/21 05:54:03
     * @Description: 浏览器提交的订单补充信息，承载草稿标识与用户文字
     * @param id 当前浏览器会话的一次性草稿标识，非空
     * @param message 用户补充的订单文字，不能为空且有长度限制
     */
    public record OrderDetailsRequest(@NotNull UUID id, @NotBlank @Size(max = MAX_QUESTION_LENGTH) String message) {
    }

    /**
     * 将网页中的历史轮次转换为模型请求需要的问答结构。
     *
     * @param request 已校验的聊天请求
     * @return 历史轮次列表；省略历史时返回空列表
     */
    private List<LlmRequest.ChatTurn> history(ChatRequest request) {
        return request.history() == null ? List.of() : request.history().stream()
                .map(turn -> new LlmRequest.ChatTurn(turn.question(), turn.answer()))
                .toList();
    }

    /**
     * 写入并刷新一行 JSON，以便网页在下一段模型回复生成前就能处理当前事件。
     *
     * @param output HTTP 响应流，由 Servlet 容器关闭
     * @param event 片段、正常结束或失败事件，非空
     * @throws UncheckedIOException 浏览器断开或响应写入失败时抛出
     */
    private void writeEvent(ServletOutputStream output, Map<String, ?> event) {
        try {
            output.write(eventWriter.writeValueAsBytes(event));
            output.write('\n');
            output.flush();
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    /**
     * 将模型连接或响应异常转换为聊天页可用的错误信息。
     *
     * @param exception 供应商客户端提供的脱敏异常信息
     * @return HTTP 502 及面向用户的提示
     */
    @ExceptionHandler(LlmException.class)
    public ResponseEntity<Map<String, String>> handleModelError(LlmException exception) {
        LOGGER.warn("网页聊天模型调用失败，reason={}", exception.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", MODEL_ERROR));
    }

    /**
     * 将无效问题或超长会话上下文转换为可读错误。
     *
     * @return HTTP 400 及聊天输入限制提示
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleInvalidRequest() {
        return ResponseEntity.badRequest().body(Map.of("error", "消息为空或对话内容超出长度限制。"));
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/19 17:52:58
     * @Description: 网页聊天的 REST 请求，承载当前问题和有上限的历史问答
     * @param message 当前问题，不能为空且长度受限
     * @param history 已完成的问答，最多四轮，允许省略
     * @param orderDraftId 当前可更正的截图订单标识，允许省略
     */
    public record ChatRequest(@NotBlank @Size(max = MAX_QUESTION_LENGTH) String message,
                              @Size(max = MAX_HISTORY_TURNS) List<@NotNull @Valid HistoryTurn> history,
                              UUID orderDraftId) {
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/19 17:52:58
     * @Description: 聊天请求的历史轮次，将用户问题和对应回复作为一组传入
     * @param question 此轮用户问题，非空且长度受限
     * @param answer 此轮模型回复，非空且长度受限
     */
    public record HistoryTurn(@NotBlank @Size(max = MAX_QUESTION_LENGTH) String question,
                              @NotBlank @Size(max = MAX_HISTORY_ANSWER_LENGTH) String answer) {
    }
}
