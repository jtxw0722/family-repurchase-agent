package com.jtxw.familyagent.infrastructure.llm;

import java.util.List;
import java.util.function.Consumer;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 17:21:29
 * @Description: 通用大模型客户端抽象，支持普通对话及包含本地工具调用的流式对话
 */
public interface LlmClient {
    /**
     * 发送包含文本和可选图片的聊天请求，不处理具体业务语义。
     *
     * @param request 供应商无关的聊天请求
     * @return 模型文本响应、实际模型、耗时和可选 token 用量
     * @throws LlmException 供应商调用失败或响应结构无效时抛出
     */
    LlmResponse chat(LlmRequest request);

    /**
     * 发送聊天请求，并按返回顺序交付回复文本。
     *
     * @param request 供应商无关的聊天请求，非空
     * @param onDelta 文本片段接收器，非空；每次收到正文时同步调用
     * @throws LlmException 供应商调用失败或未返回有效正文时抛出
     * @implSpec 未实现流式协议的客户端在完整回复后只交付一次正文。
     */
    default void streamChat(LlmRequest request, Consumer<String> onDelta) {
        onDelta.accept(chat(request).content());
    }

    /**
     * 生成一个模型轮次并识别工具请求，工具本身由应用层调度。
     *
     * @param request 当前问题及已完成的历史问答
     * @param tools 此轮提供给模型的工具定义，可为空列表
     * @param exchanges 本次问题中已经完成的工具往返，按发生顺序排列
     * @param onDelta 可见文本的接收器，非空
     * @return 正常结束的模型消息，携带工具调用时可交给应用层执行
     * @throws LlmException 当前客户端未实现工具流式调用或供应商请求失败
     */
    default LlmTool.Turn streamTurn(LlmRequest request, List<LlmTool> tools, List<LlmTool.Exchange> exchanges,
                                   Consumer<String> onDelta) {
        throw new LlmException("当前模型客户端不支持流式工具调用");
    }
}
