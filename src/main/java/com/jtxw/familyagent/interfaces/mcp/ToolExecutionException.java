package com.jtxw.familyagent.interfaces.mcp;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 14:12:37
 * @Description: MCP 工具执行异常，用于转换为 isError=true 的工具结果
 */
public class ToolExecutionException extends RuntimeException {
    /**
     * 创建用户可见的工具输入异常。
     *
     * @param message 可安全返回给客户端的错误描述
     */
    public ToolExecutionException(String message) {
        super(message);
    }

    /**
     * 创建保留底层异常原因的工具异常。
     *
     * @param message 可安全返回给客户端的错误描述
     * @param cause 校验失败的底层异常
     */
    public ToolExecutionException(String message, Throwable cause) {
        super(message, cause);
    }
}
