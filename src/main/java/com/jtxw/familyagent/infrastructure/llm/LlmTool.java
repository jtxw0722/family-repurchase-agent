package com.jtxw.familyagent.infrastructure.llm;

import java.util.List;
import java.util.Map;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 17:21:29
 * @Description: 聊天模型工具定义及一次函数调用往返的数据结构
 * @param name 工具唯一名称，非空
 * @param description 模型选择工具时使用的说明，非空
 * @param inputSchema 工具参数的 JSON Schema，顶层为对象
 */
public record LlmTool(String name, String description, Map<String, Object> inputSchema) {
    /**
     * @Author: jtxw
     * @Date: 2026/11/20 17:21:29
     * @Description: 模型请求执行的一次工具调用，使用 ID 关联工具结果
     * @param id 供应商提供的调用 ID，非空
     * @param name 模型选择的工具名，非空
     * @param arguments 工具入参的 JSON 字符串，由能力适配器解析和校验
     */
    public record Call(String id, String name, String arguments) {
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/20 17:21:29
     * @Description: 模型单轮流式回复，用于在调用工具后恢复同一个模型会话
     * @param content 助手输出的可见文本，可为空字符串
     * @param reasoningContent 兼容供应商返回的推理内容，可为空字符串，仅在同一请求内回传供应商
     * @param calls 此轮完整工具请求列表，空列表表示模型已经给出最终回复
     */
    public record Turn(String content, String reasoningContent, List<Call> calls) {
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/20 17:21:29
     * @Description: 已完成工具调用的模型轮次，供下一次模型请求组装对话
     * @param turn 触发工具调用的助手消息，非空
     * @param outputs 每个工具的 JSON 输出，与 turn.calls 的先后顺序一致
     */
    public record Exchange(Turn turn, List<String> outputs) {
    }
}
