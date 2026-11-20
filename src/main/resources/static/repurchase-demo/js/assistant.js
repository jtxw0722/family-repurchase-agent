import MarkdownIt from '../vendor/markdown-it-15.0.3.min.js';

const CHAT_ENDPOINT = '/api/assistant/chat/stream';
const IMAGE_CHAT_ENDPOINT = '/api/assistant/chat/image';
const ORDER_DETAILS_ENDPOINT = '/api/assistant/chat/image/details';
const CONFIRM_TOOL_ENDPOINT = '/api/assistant/tools/confirm';
const MAX_IMAGE_BYTES = 10 * 1024 * 1024;
const IMAGE_TYPES = new Set(['image/png', 'image/jpeg', 'image/webp']);
const MAX_HISTORY_TURNS = 4;
const MAX_QUESTION_LENGTH = 2000;
const MAX_HISTORY_ANSWER_LENGTH = 4000;
const SCROLL_TOLERANCE = 32;
const markdown = new MarkdownIt({html: false, breaks: true}).disable('image');

export function renderAssistantMarkdown(text) {
    return markdown.render(text);
}

export async function readAssistantStream(response, onDelta, onConfirmations = () => {}) {
    if (!response.ok) {
        const result = await response.json().catch(() => null);
        throw new Error(result?.error || '暂时无法收到回复，请重试。');
    }
    if (!response.body) throw new Error('浏览器未收到回复流，请重试。');

    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    try {
        while (true) {
            const {done, value} = await reader.read();
            buffer += done ? decoder.decode() : decoder.decode(value, {stream: true});
            let lineEnd = buffer.indexOf('\n');
            while (lineEnd !== -1) {
                const line = buffer.slice(0, lineEnd);
                buffer = buffer.slice(lineEnd + 1);
                const completed = line.trim() && handleStreamLine(line, onDelta, onConfirmations);
                if (completed) return completed;
                lineEnd = buffer.indexOf('\n');
            }
            if (done) {
                const completed = buffer.trim() && handleStreamLine(buffer, onDelta, onConfirmations);
                if (completed) return completed;
                throw new Error('回复提前结束，请重试。');
            }
        }
    } finally {
        await reader.cancel().catch(() => {});
        reader.releaseLock();
    }
}

function handleStreamLine(line, onDelta, onConfirmations) {
    let event;
    try {
        event = JSON.parse(line);
    } catch {
        throw new Error('回复格式异常，请重试。');
    }
    if (event?.error) throw new Error(event.error);
    if (typeof event?.delta === 'string') onDelta(event.delta);
    if (Array.isArray(event?.confirmations)) onConfirmations(event.confirmations);
    return event?.done === true ? event : null;
}

function confirmationMessage(result) {
    if (typeof result.importedCount === 'number') return result.message;
    if (typeof result.inventorySyncedCount === 'number') {
        return `保存 ${result.savedCount} 条购买记录，同步库存 ${result.inventorySyncedCount} 条，待复核 ${result.reviewCount} 条。`;
    }
    return `录入完成，保存 ${result.savedCount} 条，待复核 ${result.reviewCount} 条。`;
}

function readImage(file) {
    return new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result);
        reader.onerror = () => reject(new Error('无法读取截图，请重新选择。'));
        reader.readAsDataURL(file);
    });
}

export function initAssistant() {
    const form = document.getElementById('assistant-form');
    const dropZone = form.closest('.assistant-panel');
    const input = document.getElementById('assistant-message');
    const messages = document.getElementById('assistant-messages');
    const sendButton = document.getElementById('assistant-send');
    const status = document.getElementById('assistant-status');
    const attach = document.getElementById('assistant-attach');
    const imageInput = document.getElementById('assistant-image');
    const attachment = document.getElementById('assistant-attachment');
    const imageName = document.getElementById('assistant-image-name');
    const removeImage = document.getElementById('assistant-remove-image');
    const history = [];
    let selectedImage = null;
    let selectedDraft = null;
    let dragDepth = 0;

    function clearAttachment() {
        selectedImage = null;
        selectedDraft = null;
        imageInput.value = '';
        attachment.hidden = true;
        imageName.textContent = '';
        removeImage.textContent = '移除截图';
    }

    function selectImage(files) {
        if (sendButton.disabled || !files.length) return;
        if (files.length !== 1) {
            status.textContent = '一次只能添加一张订单截图。';
            return;
        }
        const file = files[0];
        if (!IMAGE_TYPES.has(file.type) || !file.size || file.size > MAX_IMAGE_BYTES) {
            status.textContent = '请选择 10 MB 以内的 PNG、JPEG 或 WebP 截图。';
            return;
        }
        clearAttachment();
        selectedImage = file;
        imageName.textContent = file.name;
        attachment.hidden = false;
        status.textContent = '';
    }

    attach.addEventListener('click', () => imageInput.click());
    removeImage.addEventListener('click', () => {
        clearAttachment();
        status.textContent = '';
    });
    imageInput.addEventListener('change', () => {
        selectImage(imageInput.files);
        imageInput.value = '';
    });

    dropZone.addEventListener('dragenter', event => {
        if (!event.dataTransfer?.types.includes('Files')) return;
        event.preventDefault();
        if (sendButton.disabled) return;
        dragDepth += 1;
        dropZone.classList.add('assistant-drag-over');
    });
    dropZone.addEventListener('dragover', event => {
        if (!event.dataTransfer?.types.includes('Files')) return;
        event.preventDefault();
        event.dataTransfer.dropEffect = sendButton.disabled ? 'none' : 'copy';
    });
    dropZone.addEventListener('dragleave', () => {
        dragDepth = Math.max(0, dragDepth - 1);
        if (!dragDepth) dropZone.classList.remove('assistant-drag-over');
    });
    dropZone.addEventListener('drop', event => {
        dragDepth = 0;
        dropZone.classList.remove('assistant-drag-over');
        if (!event.dataTransfer?.files.length) return;
        event.preventDefault();
        selectImage(event.dataTransfer.files);
    });

    function appendMessage(role, text) {
        const item = document.createElement('li');
        item.className = 'assistant-message assistant-message--' + role;
        const sender = document.createElement('strong');
        sender.textContent = role === 'user' ? '你' : '复购助手';
        const bubble = document.createElement(role === 'user' ? 'p' : 'div');
        bubble.textContent = text;
        if (role === 'assistant') bubble.className = 'assistant-reply';
        item.append(sender, bubble);
        messages.appendChild(item);
        return {item, bubble};
    }

    function appendConfirmations(reply, confirmations, turn) {
        if (!confirmations.length) return;
        const shouldFollow = messages.scrollHeight - messages.clientHeight - messages.scrollTop <= SCROLL_TOLERANCE;
        for (const {id, label, details, purchasePreviews} of confirmations) {
            const action = document.createElement('div');
            action.className = 'assistant-confirmation';
            if (purchasePreviews?.length) {
                reply.item.classList.add('assistant-message--purchase-preview');
                const title = document.createElement('h3');
                title.textContent = '购买预览';
                action.append(title);
                for (const fields of purchasePreviews) {
                    const card = document.createElement('dl');
                    card.className = 'assistant-purchase-fields';
                    for (const {label, value} of fields) {
                        const term = document.createElement('dt');
                        term.textContent = label;
                        const description = document.createElement('dd');
                        description.textContent = value;
                        card.append(term, description);
                    }
                    action.append(card);
                }
            } else {
                const summary = document.createElement('p');
                summary.textContent = details;
                action.append(summary);
            }
            const button = document.createElement('button');
            button.type = 'button';
            button.className = 'btn btn-secondary btn-small';
            button.textContent = label;
            const feedback = document.createElement('p');
            feedback.setAttribute('role', 'status');
            button.addEventListener('click', async () => {
                button.disabled = true;
                feedback.textContent = '正在提交…';
                try {
                    const response = await fetch(CONFIRM_TOOL_ENDPOINT, {
                        method: 'POST',
                        headers: {'Content-Type': 'application/json', Accept: 'application/json'},
                        body: JSON.stringify({id})
                    });
                    const result = await response.json();
                    if (!response.ok) throw new Error(result?.error || '操作失败。');
                    feedback.textContent = confirmationMessage(result);
                    if (typeof result.inventorySyncedCount === 'number') {
                        feedback.classList.add('assistant-confirmation-result');
                    }
                    turn.answer = (feedback.textContent + '\n' + turn.answer).slice(0, MAX_HISTORY_ANSWER_LENGTH);
                } catch (error) {
                    feedback.textContent = error instanceof TypeError ? '连接中断，请核对购买记录后再试。' : error.message;
                }
            });
            action.append(button, feedback);
            reply.item.appendChild(action);
        }
        if (shouldFollow) messages.scrollTop = messages.scrollHeight;
    }

    function selectOrderDraft(draft) {
        clearAttachment();
        selectedDraft = draft;
        imageName.textContent = '正在补充订单信息';
        removeImage.textContent = '切回普通聊天';
        attachment.hidden = false;
    }

    function appendOrderDraft(reply, id) {
        const button = document.createElement('button');
        button.type = 'button';
        button.className = 'btn btn-secondary btn-small';
        button.textContent = '补充订单信息';
        const draft = {id, button};
        button.addEventListener('click', () => {
            if (sendButton.disabled) return;
            selectOrderDraft(draft);
            status.textContent = '';
            input.focus();
        });
        const action = document.createElement('div');
        action.className = 'assistant-confirmation';
        action.append(button);
        reply.item.append(action);
        selectOrderDraft(draft);
        messages.scrollTop = messages.scrollHeight;
    }

    form.addEventListener('submit', async event => {
        event.preventDefault();
        const question = input.value.trim();
        const image = selectedImage;
        const draft = selectedDraft;
        if (sendButton.disabled) return;
        if (!question && !image) {
            status.textContent = draft ? '请先输入要补充的信息。' : '请输入消息或上传订单截图。';
            return;
        }
        // 原图只上传一次；订单追问由后续纯文字请求继续处理。
        if (image) clearAttachment();

        const displayedQuestion = image ? [question, '订单截图 · ' + image.name].filter(Boolean).join('\n') : question;
        const pendingMessage = appendMessage('user', image ? question : displayedQuestion);
        const waitingLabel = image ? '正在识别订单截图…' : draft ? '正在更新订单预览…' : '正在等待回复…';
        const reply = appendMessage('assistant', waitingLabel);
        reply.bubble.classList.add('assistant-reply--waiting');
        messages.scrollTop = messages.scrollHeight;
        input.value = '';
        input.readOnly = true;
        sendButton.disabled = true;
        attach.disabled = true;
        removeImage.disabled = true;
        status.textContent = '';
        let answer = '';
        let frame = null;
        let completed = false;
        let turn;
        let nextDraftId;
        const confirmations = [];
        function renderReply() {
            frame = null;
            const shouldFollow = messages.scrollHeight - messages.clientHeight - messages.scrollTop <= SCROLL_TOLERANCE;
            reply.bubble.classList.remove('assistant-reply--waiting');
            reply.bubble.innerHTML = renderAssistantMarkdown(answer);
            if (shouldFollow) messages.scrollTop = messages.scrollHeight;
        }

        try {
            let endpoint = CHAT_ENDPOINT;
            let body = {message: question, history};
            if (image) {
                const imageBase64 = await readImage(image);
                const thumbnail = document.createElement('img');
                thumbnail.className = 'assistant-screenshot';
                thumbnail.alt = '已发送的订单截图';
                thumbnail.addEventListener('load', () => {
                    if (reply.bubble.classList.contains('assistant-reply--waiting')) messages.scrollTop = messages.scrollHeight;
                }, {once: true});
                thumbnail.src = imageBase64;
                pendingMessage.item.append(thumbnail);
                endpoint = IMAGE_CHAT_ENDPOINT;
                body = {message: question, imageBase64};
            } else if (draft) {
                endpoint = ORDER_DETAILS_ENDPOINT;
                body = {message: question, id: draft.id};
            }
            const response = await fetch(endpoint, {
                method: 'POST',
                headers: {'Content-Type': 'application/json', Accept: 'application/x-ndjson, application/json'},
                body: JSON.stringify(body)
            }).catch(() => {
                throw new Error('聊天连接失败，请重试。');
            });
            if (draft && response.status === 409) {
                draft.button.disabled = true;
                clearAttachment();
            }
            const finalEvent = await readAssistantStream(response, delta => {
                answer += delta;
                // 同一帧合并多个片段，用完整回复渲染尚未闭合的列表或表格。
                if (frame === null && answer.trim()) frame = requestAnimationFrame(renderReply);
            }, options => confirmations.push(...options));
            if (!answer.trim()) throw new Error('模型未返回回复，请重试。');
            // 后续回答关于这张订单的问题时，模型能看到页面展示的实际试算字段。
            const previewDetails = confirmations.filter(option => option.purchasePreviews?.length)
                .map(option => option.details);
            turn = {
                question: displayedQuestion.slice(0, MAX_QUESTION_LENGTH),
                answer: [answer, ...previewDetails].join('\n').slice(0, MAX_HISTORY_ANSWER_LENGTH)
            };
            history.push(turn);
            if (history.length > MAX_HISTORY_TURNS) history.shift();
            completed = true;
            nextDraftId = finalEvent.orderDraftId;
            if (draft) {
                draft.button.disabled = true;
                clearAttachment();
            }
            status.textContent = '';
        } catch (error) {
            status.textContent = (answer.trim() ? '回复已中断。' : '') + error.message;
        } finally {
            if (frame !== null) cancelAnimationFrame(frame);
            if (answer.trim()) renderReply();
            if (completed) appendConfirmations(reply, confirmations, turn);
            if (nextDraftId) appendOrderDraft(reply, nextDraftId);
            // 保留已显示的片段，只有正常结束的问答才进入后续上下文。
            if (!completed) {
                if (!answer.trim()) {
                    pendingMessage.item.remove();
                    reply.item.remove();
                }
                input.value = question;
            }
            input.readOnly = false;
            sendButton.disabled = false;
            attach.disabled = false;
            removeImage.disabled = false;
        }
    });
}
