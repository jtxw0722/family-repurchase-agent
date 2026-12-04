package com.jtxw.familyagent.application;

import com.jtxw.familyagent.infrastructure.llm.PromptTemplate;
import com.jtxw.familyagent.infrastructure.config.AssistantChatProperties;
import com.jtxw.familyagent.infrastructure.llm.LlmClient;
import com.jtxw.familyagent.infrastructure.llm.LlmException;
import com.jtxw.familyagent.infrastructure.llm.LlmRequest;
import com.jtxw.familyagent.infrastructure.llm.LlmTool;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * @Author: jtxw
 * @Date: 2026/11/21 05:31:15
 * @Description: 网页聊天应用服务，协调用户意图、本地 MCP 工具、入库确认和流式回复
 */
@Service
public class AssistantApplicationService {
    /** 网页聊天的模型调用场景标识，固定非空。 */
    private static final String CHAT_SCENE = "assistant_chat";

    /** 单次聊天问题可以调用模型的最大轮数，包含最终回答。 */
    private static final int MAX_MODEL_TURNS = 4;

    /** 与库存和补货提醒一致的自然日时区。 */
    private static final ZoneId INVENTORY_ZONE = ZoneId.of("Asia/Shanghai");

    /** 网页聊天专用模型客户端，非空。 */
    private final LlmClient assistantLlmClient;

    /** 网页聊天的模型名称和连接配置，非空。 */
    private final AssistantChatProperties properties;

    /** 网页聊天工具定义与执行入口，非空。 */
    private final AssistantToolGateway toolGateway;

    /**
     * 注入网页聊天专用客户端和配置。
     *
     * @param assistantLlmClient 网页聊天专用模型客户端
     * @param properties 网页聊天配置
     * @param toolGateway MCP 工具的定义与执行入口
     */
    public AssistantApplicationService(@Qualifier("assistantLlmClient") LlmClient assistantLlmClient,
                                       AssistantChatProperties properties, AssistantToolGateway toolGateway) {
        this.assistantLlmClient = assistantLlmClient;
        this.properties = properties;
        this.toolGateway = toolGateway;
    }

    /**
     * 判断部署者是否已完成聊天模型配置。
     *
     * @return 配置可用时为 true，不调用外部服务
     */
    public boolean isConfigured() {
        return properties.isConfigured();
    }

    /**
     * 将当前消息和已完成的历史问答发送给配置的模型服务。
     *
     * @param message 当前用户输入，非空
     * @param history 客户端附带的近期问答，可为空列表
     * @param onConfirmation 收集待用户确认的入库操作
     * @return 模型回复正文
     * @throws LlmException 模型调用失败或响应无有效正文时抛出
     */
    public String chat(String message, List<LlmRequest.ChatTurn> history,
                       Consumer<AssistantToolGateway.Confirmation> onConfirmation) {
        StringBuilder answer = new StringBuilder();
        streamChat(message, history, answer::append, onConfirmation);
        return answer.toString();
    }

    /**
     * 根据模型请求执行查询、生成报告或准备入库，将结果回传模型并流式输出答复。
     *
     * @param message 当前问题，非空
     * @param history 最近问答，可为空
     * @param onDelta 接收回复片段的回调，非空
     * @param onConfirmation 接收待用户确认的入库操作，非空
     * @throws LlmException 模型调用失败、流式回复不完整或工具轮数超限时抛出
     */
    public void streamChat(String message, List<LlmRequest.ChatTurn> history, Consumer<String> onDelta,
                           Consumer<AssistantToolGateway.Confirmation> onConfirmation) {
        LlmRequest request = chatRequest(message, history);
        List<LlmTool> definitions = toolGateway.tools();
        List<LlmTool.Exchange> completedExchanges = new ArrayList<>();
        Map<String, String> outputsByCall = new HashMap<>();
        for (int round = 1; round <= MAX_MODEL_TURNS; round++) {
            LlmTool.Turn turn = assistantLlmClient.streamTurn(request, definitions, completedExchanges, onDelta);
            if (turn.calls().isEmpty()) {
                return;
            }
            if (round == MAX_MODEL_TURNS) {
                throw new LlmException("聊天工具调用轮数超限");
            }
            // 同一问答中模型可能重复请求相同工具，复用结果，避免重复生成报告或弹出确认。
            List<String> outputs = turn.calls().stream().map(call ->
                    outputsByCall.computeIfAbsent(call.name() + "\n" + call.arguments(), key -> {
                        AssistantToolGateway.Result result = toolGateway.execute(call, false);
                        if (result.confirmation() != null) {
                            onConfirmation.accept(result.confirmation());
                        }
                        return result.content();
                    })).toList();
            completedExchanges.add(new LlmTool.Exchange(turn, outputs));
        }
    }

    /**
     * 执行从当前浏览器会话取得的待确认命令。
     *
     * @param confirmation 服务端在试算或准备时保存的操作
     * @return 操作结果 JSON；确认导入或录入成功时写入购买记录
     */
    public String confirm(AssistantToolGateway.Confirmation confirmation) {
        return toolGateway.execute(confirmation.call(), true).content();
    }

    /**
     * 组装两个聊天入口共用的模型请求，保留原始对话正文。
     *
     * @param message 当前问题
     * @param history 历史问答
     * @return 带有助手系统提示词的模型请求
     */
    private LlmRequest chatRequest(String message, List<LlmRequest.ChatTurn> history) {
        LocalDate today = LocalDate.now(INVENTORY_ZONE);
        String systemPrompt = PromptTemplate.CHAT_SYSTEM.render(today);
        if (message.contains("周末") || message.contains("週末")) {
            LocalDate endOfWeekend = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
            systemPrompt += PromptTemplate.CHAT_WEEKEND.render(endOfWeekend);
        }
        return new LlmRequest(CHAT_SCENE, null, systemPrompt, message,
                properties.model(), null, null, List.of(), history);
    }
}
