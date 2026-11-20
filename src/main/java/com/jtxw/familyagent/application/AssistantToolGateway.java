package com.jtxw.familyagent.application;

import com.jtxw.familyagent.application.command.RecordPurchaseCommand;
import com.jtxw.familyagent.infrastructure.llm.LlmTool;

import java.util.List;
import java.util.Set;

/**
 * @Author: jtxw
 * @Date: 2026/11/21 05:54:03
 * @Description: 网页助手调用本地 MCP 工具的边界，提供工具结果及需用户确认的入库操作
 */
public interface AssistantToolGateway {
    /**
     * 返回可向模型公开的工具定义。
     *
     * @return 当前可用的工具定义，查询定义本身无副作用
     */
    List<LlmTool> tools();

    /**
     * 按工具定义执行查询、预览或已确认的操作。
     *
     * @param call 含工具名和参数的模型调用
     * @param confirmed 是否来自服务器记录的用户确认，模型回合一律传 false
     * @return 供模型使用的 JSON 摘要及可选确认信息
     */
    Result execute(LlmTool.Call call, boolean confirmed);

    /**
     * @Author: jtxw
     * @Date: 2026/11/20 17:32:01
     * @Description: 工具执行或预览结果，同时携带网页确认所需的摘要
     * @param content 发给调用方的 JSON 摘要，非空
     * @param confirmation 待确认操作，立即执行或失败时为空
     */
    record Result(String content, Confirmation confirmation) {
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/21 05:54:03
     * @Description: 由服务端生成的待入库操作，保留用户确认前看到的参数摘要
     * @param call 待执行的原始工具请求，截图确认时为空，仅服务端保存
     * @param label 确认按钮的文案，非空
     * @param details 用户核对的文件或购买信息，非空
     * @param inventoryCommand 截图确认后才执行的购买保存命令，普通工具确认时为空
     * @param inventoryNames 本次预览确认纳入库存管理的归一化商品名，普通工具为空集合
     * @param purchasePreviews 截图试算后逐条生成的预览字段，普通工具为空列表
     */
    record Confirmation(LlmTool.Call call, String label, String details, RecordPurchaseCommand inventoryCommand,
                        Set<String> inventoryNames,
                        List<List<PreviewField>> purchasePreviews) {
        /**
         * 创建普通聊天工具的确认信息。
         *
         * @param call 待执行的模型工具请求
         * @param label 显示给用户的确认按钮
         * @param details 用户可见的参数摘要
         */
        public Confirmation(LlmTool.Call call, String label, String details) {
            this(call, label, details, null, Set.of(), List.of());
        }
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/21 04:59:18
     * @Description: 订单截图购买预览中的单个展示字段
     * @param label 面向用户的字段名，非空
     * @param value 待核对的实际试算结果或截图信息，非空
     */
    record PreviewField(String label, String value) {
    }
}
