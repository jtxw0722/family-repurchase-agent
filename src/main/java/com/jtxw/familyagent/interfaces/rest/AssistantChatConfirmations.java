package com.jtxw.familyagent.interfaces.rest;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.jtxw.familyagent.application.AssistantScreenshotService;
import com.jtxw.familyagent.application.AssistantToolGateway;
import jakarta.servlet.http.HttpSession;
import org.springframework.web.util.WebUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/**
 * @Author: jtxw
 * @Date: 2026/11/21 05:54:03
 * @Description: 在浏览器会话内暂存待确认工具参数和不含图片的订单草稿
 */
final class AssistantChatConfirmations {
    /** 当前会话中保存待操作集合的属性名。 */
    private static final String SESSION_KEY = AssistantChatConfirmations.class.getName();

    /** 每个会话可同时保存的待确认操作上限。 */
    private static final int MAX_PENDING = 12;

    /** 用户可以确认操作或补充订单的最长时间。 */
    private static final Duration VALIDITY = Duration.ofMinutes(15);

    /** 以一次性 ID 为键按生成顺序保存待操作，访问时持有当前会话的锁。 */
    private final LinkedHashMap<UUID, Pending> pendingById = new LinkedHashMap<>();

    /**
     * 保存可补充或更正的草稿及同版本的确认项，原图不进入会话。
     *
     * @param session 当前浏览器的会话
     * @param draft 当前草稿，为空时无需暂存
     * @param confirmation 此版本可执行的确认项，草稿待补充时为空
     * @return 草稿及确认项共用的临时标识，草稿为空时返回空
     */
    static UUID publishOrder(HttpSession session, AssistantScreenshotService.Draft draft,
                             AssistantToolGateway.Confirmation confirmation) {
        if (draft == null) {
            return null;
        }
        synchronized (WebUtils.getSessionMutex(session)) {
            AssistantChatConfirmations state = stateFor(session);
            return state.add(draft, confirmation, Instant.now());
        }
    }

    /**
     * 读取并消费指定草稿的一次补充机会，旧请求不会覆盖新草稿。
     *
     * @param session 当前浏览器的会话
     * @param id 本轮回复所绑定的草稿标识
     * @return 可补充的草稿，标识不符或已过期时为空
     */
    static AssistantScreenshotService.Draft takeDraft(HttpSession session, UUID id) {
        synchronized (WebUtils.getSessionMutex(session)) {
            AssistantChatConfirmations state = (AssistantChatConfirmations) session.getAttribute(SESSION_KEY);
            Pending pending = state == null ? null : state.pendingById.get(id);
            if (pending == null || pending.draft() == null || !Instant.now().isBefore(pending.expiresAt())) {
                return null;
            }
            // 补充与确认共享一个版本。抢先消费的一方使另一方旧请求失效。
            state.pendingById.remove(id);
            return pending.draft();
        }
    }

    /** @param session 已持有锁的浏览器会话 @return 当前操作状态，首次使用时在会话中创建 */
    private static AssistantChatConfirmations stateFor(HttpSession session) {
        AssistantChatConfirmations state = (AssistantChatConfirmations) session.getAttribute(SESSION_KEY);
        if (state == null) {
            state = new AssistantChatConfirmations();
            session.setAttribute(SESSION_KEY, state);
        }
        return state;
    }

    /**
     * 发布确认选项，仅向浏览器返回确认 ID 及用户可见的摘要。
     *
     * @param session 当前浏览器的会话
     * @param confirmations 此轮准备完成的操作
     * @return 可显示给用户的确认选项
     */
    static List<Option> publish(HttpSession session, List<AssistantToolGateway.Confirmation> confirmations) {
        if (confirmations.isEmpty()) {
            return List.of();
        }
        synchronized (WebUtils.getSessionMutex(session)) {
            AssistantChatConfirmations state = stateFor(session);
            Instant now = Instant.now();
            List<Option> options = new ArrayList<>(confirmations.size());
            for (AssistantToolGateway.Confirmation confirmation : confirmations) {
                options.add(option(state.add(null, confirmation, now), confirmation));
            }
            return options;
        }
    }

    private UUID add(AssistantScreenshotService.Draft draft, AssistantToolGateway.Confirmation confirmation, Instant now) {
        pendingById.values().removeIf(pending -> !now.isBefore(pending.expiresAt()));
        if (pendingById.size() >= MAX_PENDING) {
            pendingById.remove(pendingById.keySet().iterator().next());
        }
        UUID id = UUID.randomUUID();
        pendingById.put(id, new Pending(confirmation, draft, now.plus(VALIDITY)));
        return id;
    }

    static Option option(UUID id, AssistantToolGateway.Confirmation confirmation) {
        return new Option(id, confirmation.label(), confirmation.details(), confirmation.purchasePreviews());
    }

    /**
     * 在当前会话中取出并消费确认选项，重复提交或超时返回空。
     *
     * @param session 当前浏览器的会话
     * @param id 浏览器确认的选项标识
     * @return 可执行一次的原始命令，找不到或已过期时为空
     */
    static AssistantToolGateway.Confirmation take(HttpSession session, UUID id) {
        synchronized (WebUtils.getSessionMutex(session)) {
            AssistantChatConfirmations state = (AssistantChatConfirmations) session.getAttribute(SESSION_KEY);
            Pending pending = state == null ? null : state.pendingById.get(id);
            if (pending == null || pending.confirmation() == null || !Instant.now().isBefore(pending.expiresAt())) {
                return null;
            }
            state.pendingById.remove(id);
            return pending.confirmation();
        }
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/21 04:59:18
     * @Description: 浏览器可见的工具确认选项，不包含可执行参数
     * @param id 当前浏览器会话的一次性标识
     * @param label 确认按钮文字
     * @param details 供用户核对的纯文本摘要
     * @param purchasePreviews 仅在截图预览中返回逐项核对字段
     */
    record Option(UUID id, String label, String details,
                  @JsonInclude(JsonInclude.Include.NON_EMPTY)
                  List<List<AssistantToolGateway.PreviewField>> purchasePreviews) {
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/20 17:32:01
     * @Description: 服务端暂存的工具命令及确认截止时间
     * @param confirmation 只在服务器端保存的完整操作
     * @param draft 截图订单的当前草稿，普通工具确认时为空
     * @param expiresAt 接受补充或确认的截止时间
     */
    private record Pending(AssistantToolGateway.Confirmation confirmation, AssistantScreenshotService.Draft draft,
                           Instant expiresAt) {
    }
}
