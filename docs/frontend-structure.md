# 前端结构

内置网页位于 `src/main/resources/static/repurchase-demo/`，入口为 `/repurchase-demo/index.html`。页面使用原生 HTML、CSS 和 ES Module。Markdown-it 随静态资源发布，前端无需单独构建。

```text
repurchase-demo/
  index.html                  品牌按钮、功能导航和模块挂载点
  favicon.png
  css/styles.css              页面样式
  modules/
    assistant.html            助手会话、历史价格与补货看板
    compare.html              价格比价
    purchases.html            购买记录查询
    record.html               记录样本与截图预览
    normalization.html        规则管理与历史样本重算
    order-import.html         订单导入
    inventory.html            库存复购
  js/
    app.js                    加载模板、初始化模块、显示重试入口
    navigation.js             首页、页签、助手浮球与使用说明
    assistant.js              流式聊天、截图识别、订单补充和确认
    dashboard.js              看板刷新、品类筛选和结果展示
    compare.js                比价表单、规则选择和结果展示
    purchases.js              购买记录查询与结果展示
    record.js                 样本试算和保存
    record-image.js           文件选择、拖放粘贴、识别与候选预览
    normalization.js          规则库、编码建议和历史样本处理
    order-import.js           上传、预览、编辑、勾选和提交
    inventory.js              库存详情、周期设置、排序和历史同步
    actions.js                通用提交按钮与请求分发
    config.js                 共用接口地址和展示常量
    state.js                  跨模块共享的页面内存状态
    shared.js                 DOM、请求和格式化辅助函数
  vendor/
    markdown-it-15.0.3.min.js   聊天 Markdown 渲染
    markdown-it-LICENSE.txt
```

## 模块加载与导航

`index.html` 加载 `app.js`。入口并行请求七个 HTML 片段，全部成功后挂载到 `#modules-root`，将记录样本的截图预览遮罩移到 `body`，再初始化模块并启用导航。任何模板加载失败都会在挂载区显示错误和「重新加载」按钮。

品牌按钮返回助手首页，其他六项功能通过页签切换。模块只挂载一次，切换时保留原有表单、结果和预览。需要 DOM 或依赖其他模块初始化状态的逻辑放在挂载后的初始化函数中。

## 助手、看板与页面状态

- 助手在首页展示，其他功能页可从浮球打开同一个会话。切换展示方式时，会话消息、草稿引用和进行中的响应保留在原节点。
- `assistant.js` 按行读取文字聊天、截图识别和订单补充接口返回的 NDJSON。文字请求携带最多四轮近期问答。需要用户确认的操作通过 `/api/assistant/tools/confirm` 提交服务端生成的确认 ID。回复由 Markdown-it 渲染，HTML 和 Markdown 图片均禁用。
- 初次进入首页、返回首页或手动刷新时，`dashboard.js` 分别请求 `/api/dashboard/prices` 和 `/api/inventory/replenishment-overview`。历史价格按品类在浏览器内筛选，补货看板按「已触发补货提醒」和「即将到提醒日」分组。刷新时只接受最新一轮响应。
- `state.js` 保存跨模块共享的规则库、在线导入预览和样本截图状态。聊天历史由助手模块维护。浏览器中的临时状态随页面刷新重置。

## 前端检查

```shell
node --test src/test/js/*.test.cjs
```

测试直接读取当前模块源码和 HTML 片段，覆盖模块链接、挂载时序、加载失败重试及主要交互。ES Module 运行检查由测试脚本为子进程传入 `--experimental-vm-modules`。

用浏览器验证时，通过 Spring Boot 提供的 HTTP 地址访问页面。以 `target/classes` 运行应用时，可用 `mvn resources:resources` 同步修改后的静态资源。
