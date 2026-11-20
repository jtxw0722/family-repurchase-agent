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

    /** 待补充订单按标识独立保存，避免并行的订单互相覆盖。 */
    private final LinkedHashMap<UUID, PendingDraft> draftsById = new LinkedHashMap<>();

    /**
     * 保存可补充的草稿。草稿包含订单字段，原图不进入会话。
     *
     * @param session 当前浏览器的会话
     * @param draft 待补充草稿，为空时无需暂存
     * @return 当前草稿的临时标识，没有待补充草稿时为空
     */
    static UUID publishDraft(HttpSession session, AssistantScreenshotService.Draft draft) {
        if (draft == null) {
            return null;
        }
        synchronized (WebUtils.getSessionMutex(session)) {
            AssistantChatConfirmations state = stateFor(session);
            Instant now = Instant.now();
            state.draftsById.values().removeIf(pending -> !now.isBefore(pending.expiresAt()));
            if (state.draftsById.size() >= MAX_PENDING) {
                state.draftsById.remove(state.draftsById.keySet().iterator().next());
            }
            UUID id = UUID.randomUUID();
            state.draftsById.put(id, new PendingDraft(draft, now.plus(VALIDITY)));
            return id;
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
            PendingDraft pending = state == null ? null : state.draftsById.remove(id);
            return pending != null && Instant.now().isBefore(pending.expiresAt()) ? pending.draft() : null;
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
            state.pendingById.values().removeIf(pending -> !now.isBefore(pending.expiresAt()));
            List<Option> options = new ArrayList<>(confirmations.size());
            for (AssistantToolGateway.Confirmation confirmation : confirmations) {
                if (state.pendingById.size() >= MAX_PENDING) {
                    state.pendingById.remove(state.pendingById.keySet().iterator().next());
                }
                UUID id = UUID.randomUUID();
                state.pendingById.put(id, new Pending(confirmation, now.plus(VALIDITY)));
                options.add(new Option(id, confirmation.label(), confirmation.details(), confirmation.purchasePreviews()));
            }
            return options;
        }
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
            Pending pending = state == null ? null : state.pendingById.remove(id);
            return pending != null && Instant.now().isBefore(pending.expiresAt()) ? pending.confirmation() : null;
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
     * @param expiresAt 确认接受的截止时间
     */
    private record Pending(AssistantToolGateway.Confirmation confirmation, Instant expiresAt) {
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/21 05:54:03
     * @Description: 会话内可补充一次的结构化订单草稿及其有效期
     * @param draft 仅服务端保存的订单字段，非空
     * @param expiresAt 草稿的补充截止时间，非空
     */
    private record PendingDraft(AssistantScreenshotService.Draft draft, Instant expiresAt) {
    }
}
