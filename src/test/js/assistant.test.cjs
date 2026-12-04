'use strict';

const assert = require('node:assert/strict');
const test = require('node:test');
const vm = require('node:vm');
const {read} = require('./helpers/frontend-source.cjs');

function moduleUrl(source) {
    return 'data:text/javascript;base64,' + Buffer.from(source).toString('base64');
}

const markdownUrl = moduleUrl(read('vendor/markdown-it-15.0.3.min.js'));
const assistant = import(moduleUrl(read('js/assistant.js')
    .replace('../vendor/markdown-it-15.0.3.min.js', markdownUrl)));

const presets = JSON.parse(read('../../prompts/public/v1/presets.json'));
async function assistantHarness(options = {}) {
    const nodes = new Map();
    const requests = [];
    const panel = makeNode();
    function makeNode() {
        const events = new Map();
        return {
            children: [], value: '', textContent: '', hidden: false, classList: {add() {}, remove() {}},
            get childElementCount() { return this.children.length; },
            addEventListener(name, callback) { events.set(name, callback); },
            dispatch(name, event) { return events.get(name)(event); },
            append(...items) { items.forEach(item => this.appendChild(item)); },
            appendChild(item) { item.parent = this; this.children.push(item); },
            remove() { this.parent.children.splice(this.parent.children.indexOf(this), 1); },
            closest() { return panel; },
            focus() { this.focused = true; },
            setRangeText(text, start, end) {
                this.value = this.value.slice(0, start) + text + this.value.slice(end);
            }
        };
    }
    const get = name => {
        if (!nodes.has(name)) nodes.set(name, makeNode());
        return nodes.get(name);
    };
    const input = get('message');
    input.maxLength = 2000;
    let keyboardSubmit;
    const send = () => get('form').dispatch('submit', {preventDefault() {}});
    get('form').requestSubmit = button => {
        assert.equal(button, get('send'));
        keyboardSubmit = send();
    };
    if (options.history) get('messages').append(makeNode());
    const context = vm.createContext({
        presets,
        document: {getElementById: id => get(id.replace(/^assistant-/, '')), createElement: makeNode},
        MarkdownIt: class { disable() { return this; } render(text) { return text; } },
        TextDecoder,
        FileReader: class {
            readAsDataURL() { this.result = 'data:image/png;base64,c2NyZWVuc2hvdA=='; this.onload(); }
        },
        requestAnimationFrame: () => 1, cancelAnimationFrame() {},
        async fetch(url, request) {
            requests.push({url, body: JSON.parse(request.body)});
            return options.rejectRequests ? new Response('{"error":"请稍后重试"}', {status: 503})
                : new Response('{"delta":"已收到。"}\n{"done":true}\n');
        }
    });
    const source = read('js/assistant.js').replace(/^import .*\r?\n/m, '').replace(/\bexport /g, '');
    vm.runInContext(source + '\ninitAssistant(Promise.resolve(presets));', context);
    await new Promise(setImmediate);
    return {
        get, input, requests,
        clickPrompt(textContent) { get('starters').dispatch('click', {target:{closest:() => ({textContent})}}); },
        send,
        pressKey(overrides = {}) {
            keyboardSubmit = undefined;
            const event = {key:'Enter', defaultPrevented:false,
                preventDefault() { this.defaultPrevented = true; }, ...overrides};
            input.dispatch('keydown', event);
            return {prevented:event.defaultPrevented, submitted:keyboardSubmit};
        }
    };
}

test('空聊天在消息区上方展示三个轻量快捷提问，点击只填入且保留草稿', async () => {
    const markup = read('modules/assistant.html');
    assert.doesNotMatch(markup, /今天想了解什么|assistant-starter-choices/);
    assert.match(markup, /<ol id="assistant-messages"[^>]*><\/ol>/);
    assert.doesNotMatch(markup, /<ol id="assistant-messages"[^>]*\bhidden\b/);
    assert.ok(markup.indexOf('id="assistant-starters"') < markup.indexOf('id="assistant-messages"'));
    assert.ok(markup.indexOf('id="assistant-messages"') < markup.indexOf('id="assistant-form"'));
    assert.match(markup, /placeholder="输入商品名称、价格或你想了解的问题，也可以上传商品或订单截图。"/);
    const app = await assistantHarness();
    const prompts = app.get('starters').children.map(button => button.textContent);
    assert.deepEqual(prompts, presets.starters);
    assert.equal(prompts.length, 3);
    assert.equal(app.get('starters').hidden, false);
    assert.equal(app.get('messages').hidden, false);
    for (const prompt of prompts) {
        app.input.value = '';
        app.clickPrompt(prompt);
        assert.equal(app.input.value, prompt);
        assert.equal(app.input.focused, true);
    }
    app.input.value = '猫粮 106 元 2.5 kg';
    app.clickPrompt(prompts[0]);
    assert.equal(app.input.value, '猫粮 106 元 2.5 kg\n' + prompts[0]);
    app.input.value = '字'.repeat(2000);
    app.clickPrompt(prompts[1]);
    assert.equal(app.input.value, '字'.repeat(2000));
    assert.match(app.get('status').textContent, /字数上限/);
    assert.equal(app.requests.length, 0);
});

test('发送编辑后的文字按原流程保留对话，已有消息时隐藏初始提问', async () => {
    const app = await assistantHarness();
    app.clickPrompt('查询商品历史价格');
    app.input.value = '查询猫砂最近三个月的历史价格';
    await app.send();
    assert.equal(app.requests[0].url, '/api/assistant/chat/stream');
    assert.equal(app.requests[0].body.message, '查询猫砂最近三个月的历史价格');
    assert.equal(app.get('messages').childElementCount, 2);
    assert.equal(app.get('messages').hidden, false);
    assert.equal(app.get('starters').hidden, true);
    app.input.value = '最近一次多少钱？';
    await app.send();
    assert.deepEqual(app.requests[1].body.history, [{question:'查询猫砂最近三个月的历史价格', answer:'已收到。'}]);
    assert.equal((await assistantHarness({history:true})).get('starters').hidden, true);
});

test('首次发送失败时保留空消息区并恢复轻量快捷提问', async () => {
    const app = await assistantHarness({rejectRequests:true});
    app.input.value = '查看库存与补货时间';
    await app.send();
    assert.equal(app.get('messages').childElementCount, 0);
    assert.equal(app.get('messages').hidden, false);
    assert.equal(app.get('starters').hidden, false);
    assert.equal(app.input.value, '查看库存与补货时间');
});

test('Enter 复用发送表单，等待回复和按键长按时不会重复发送', async () => {
    const app = await assistantHarness();
    const empty = app.pressKey();
    assert.equal(empty.prevented, true);
    await empty.submitted;
    assert.match(app.get('status').textContent, /请输入消息或上传截图/);
    app.input.value = '查猫粮库存';
    const first = app.pressKey();
    assert.equal(first.prevented, true);
    assert.equal(app.pressKey().submitted, undefined);
    await first.submitted;
    app.input.value = '第二条草稿';
    assert.equal(app.pressKey({repeat:true}).submitted, undefined);
    assert.equal(app.input.value, '第二条草稿');
    assert.equal(app.requests.length, 1);
    assert.equal(app.requests[0].body.message, '查猫粮库存');
});

test('Shift+Enter 与输入法确认保留原生输入行为', async () => {
    const app = await assistantHarness();
    app.input.value = '正在编辑';
    for (const event of [{shiftKey:true}, {isComposing:true}, {keyCode:229}, {ctrlKey:true}, {altKey:true}, {metaKey:true}, {key:'字'}]) {
        const key = app.pressKey(event);
        assert.equal(key.prevented, false);
        assert.equal(key.submitted, undefined);
    }
    assert.equal(app.input.value, '正在编辑');
    assert.equal(app.requests.length, 0);
});

test('选中图片和点击快捷提问只准备输入，发送时仍走图片入口', async () => {
    const app = await assistantHarness();
    app.get('image').files = [{name:'商品.png', type:'image/png', size:100}];
    app.get('image').dispatch('change');
    app.clickPrompt('这款商品现在值得买吗？');
    assert.equal(app.get('attachment').hidden, false);
    assert.equal(app.get('image-name').textContent, '商品.png');
    assert.equal(app.requests.length, 0);
    await app.pressKey().submitted;
    assert.deepEqual(app.requests, [{url:'/api/assistant/chat/image', body:{
        message:'这款商品现在值得买吗？', imageBase64:'data:image/png;base64,c2NyZWVuc2hvdA=='
    }}]);
    assert.equal(app.get('starters').hidden, true);
});

test('助手回复渲染标题、分隔线、加粗列表和表格，HTML 与不安全链接无法变成可执行内容', async () => {
    const {renderAssistantMarkdown} = await assistant;
    const html = renderAssistantMarkdown([
        '### 查看历史价格', '', '- **当前是低价**', '', '---', '',
        '| 规格 | 单价 |', '| --- | --- |', '| 2.7kg | 4.63 元 |', '',
        '<img src=x onerror=alert(1)>', '[恶意链接](javascript:alert(1))'
    ].join('\n'));
    assert.match(html, /<h3>查看历史价格<\/h3>/);
    assert.match(html, /<li><strong>当前是低价<\/strong><\/li>/);
    assert.match(html, /<hr>/);
    assert.match(html, /<table>[\s\S]*<td>4\.63 元<\/td>/);
    assert.match(html, /&lt;img/);
    assert.doesNotMatch(html, /<img|href="javascript:/i);
});

test('流式解码在未完成时交付正文，支持跨网络片段的中文和 JSON 行', async () => {
    const {readAssistantStream} = await assistant;
    let streamController;
    const received = [];
    let firstDelta;
    const firstChunk = new Promise(resolve => { firstDelta = resolve; });
    const response = new Response(new ReadableStream({
        start(controller) { streamController = controller; }
    }));
    const reading = readAssistantStream(response, text => {
        received.push(text);
        firstDelta();
    });
    const line = new TextEncoder().encode('{"delta":"猫砂"}\n');
    streamController.enqueue(line.slice(0, 11));
    streamController.enqueue(line.slice(11));
    await firstChunk;
    assert.deepEqual(received, ['猫砂']);
    streamController.enqueue(new TextEncoder().encode('{"done":true}\n'));
    streamController.close();
    await reading;
});

test('流式错误和缺少完成事件的回复均拒绝作为完整答复', async () => {
    const {readAssistantStream} = await assistant;
    const received = [];
    await assert.rejects(readAssistantStream(new Response('{"delta":"部分"}\n{"error":"服务中断"}\n'),
        text => received.push(text)), /服务中断/);
    assert.deepEqual(received, ['部分']);
    await assert.rejects(readAssistantStream(new Response('{"delta":"部分"}\n'), () => {}), /提前结束/);
});

test('流式确认事件交给操作按钮，确认摘要不混入模型正文', async () => {
    const {readAssistantStream} = await assistant;
    const text = [];
    const options = [];
    const confirmation = {id: 'synthetic-id', label: '确认导入', details: 'examples/sample_orders.csv'};
    const events = [{delta: '请核对待导入的文件。'}, {confirmations: [confirmation]}, {done: true}];
    await readAssistantStream(new Response(events.map(event => JSON.stringify(event)).join('\n')),
        delta => text.push(delta), available => options.push(...available));
    assert.deepEqual(text, ['请核对待导入的文件。']);
    assert.deepEqual(options, [confirmation]);
});
