import { $, getJson, postJson, htmlEscape, formatQuantity } from "./shared.js";
import { importEstimateSummary } from "./order-import.js";

const endpoint = '/api/tools/import-review';
const reasons = {
    PRODUCT_NAME_NORMALIZATION_REVIEW: '标准商品待确认',
    QUANTITY_UNIT_PARSE_REVIEW: '规格或数量待确认',
    ORDER_IMPORT_PARSE_ERROR: '原始字段解析失败',
    DUPLICATE_ORDER: '疑似重复订单',
    ZERO_PAYMENT: '零实付金额待确认',
    IMPORT_AUTOMATIC_EXCLUSION: '请重新确认商品及规格',
    ORDER_PAYMENT_STAGE_REVIEW: '定金或尾款需核对是否为有效实物购买及统计金额'
};

export function importReviewMarkup(groups) {
    if (!groups.length) return '<p>暂无导入审核记录。</p>';
    return groups.map((group, index) => {
        const first = group.rows[0];
        const candidates = group.candidates.length ? group.candidates.join('、') : '暂无候选';
        const rows = group.rows.map(row => {
            const batch = row.batchId == null ? row.sourceBatch : '#' + row.batchId;
            const excluded = !row.pendingReasons && row.decision === 'exclude';
            const status = row.pendingReasons
                ? (row.reopened ? '已恢复待审核 · ' : '') + row.pendingReasons.split(',')
                    .map(reason => reasons[reason] || '金额或订单信息待核对').join('、')
                : (excluded ? ('已排除（' + (row.exclusionMode === 'automatic' ? '自动' : '人工') + '） · '
                    + (row.exclusionReason || '审核排除')) : '已确认');
            const selection = excluded
                ? '<button type="button" class="btn btn-secondary btn-small" data-review-reopen-id="' + Number(row.id) + '">撤销排除</button>'
                : '<input type="checkbox" data-review-id="' + Number(row.id)
                    + '" aria-label="选择购买记录 ' + Number(row.id) + '">';
            const sourceAmounts = [
                row.sourceProductAmount == null ? '' : '商品单件 ¥' + row.sourceProductAmount,
                row.sourceOrderPaid == null ? '' : '整单实付 ¥' + row.sourceOrderPaid
            ].filter(Boolean).join(' / ');
            const quantity = row.quantity == null ? '待核对' : formatQuantity(row.quantity) + ' ' + (row.unit || '');
            return '<tr><td>' + selection + '</td><td>' + htmlEscape(row.title)
                + '</td><td>' + htmlEscape(row.sku || '无规格')
                + '</td><td>' + htmlEscape(row.sourcePurchaseDate || row.purchaseDate || '待核对')
                + '</td><td>' + htmlEscape(row.pieces == null ? '未知' : row.pieces)
                + '</td><td>' + htmlEscape(sourceAmounts || '暂无原始金额')
                + '</td><td>' + htmlEscape(quantity) + '</td><td>' + htmlEscape(row.amount == null ? '待核对' : row.amount)
                + '</td><td>' + htmlEscape([batch || '历史记录', row.sourceRow == null ? '' : '第 ' + row.sourceRow + ' 行'].join(' '))
                + '</td><td>' + htmlEscape(status) + '</td></tr>';
        }).join('');
        return '<details data-review-group="' + index + '"><summary>' + htmlEscape(first.title)
            + ' · ' + group.rows.length + ' 条 · ' + htmlEscape(first.sku || '无规格')
            + '</summary><p>候选 ' + htmlEscape(candidates) + '，同身份购买 ' + Number(first.historicalPurchases)
            + ' 次，归属 ' + htmlEscape(first.owner || '') + '</p>'
            + (group.rows.some(row => row.pendingReasons || row.decision !== 'exclude')
                ? '<button type="button" data-review-select-group="' + index + '" class="btn btn-secondary btn-small">勾选本组</button>' : '')
            + '<div class="table-wrap"><table><thead><tr><th>操作</th><th>原始名称</th><th>原始规格</th>'
            + '<th>原始购买日期</th><th>原始件数</th><th>原始金额</th><th>标准含量</th><th>统计金额</th><th>导入来源</th><th>审核状态</th>'
            + '</tr></thead><tbody>' + rows + '</tbody></table></div></details>';
    }).join('');
}

export function initImportReview() {
    const panel = $('import-review-list');
    if (!panel) return;
    const feedback = $('import-review-feedback');
    const status = $('import-review-counts');
    const rule = $('import-review-rule');
    const showResolved = $('import-review-show-resolved');
    const controls = ['load-import-reviews','import-review-confirm','import-review-exclude','import-review-show-resolved']
        .map(id => $(id));
    let busy = false;

    async function refresh() {
        const existingRule = rule.value;
        const [queue, library] = await Promise.all([
            getJson(endpoint + '?includeResolved=' + showResolved.checked), getJson('/api/tools/normalization-library')
        ]);
        const counts = queue.counts;
        status.textContent = '累计 ' + counts.total + ' 条，已确认 ' + counts.confirmed
            + '，已排除 ' + counts.excluded + '，待审核 ' + counts.pending;
        panel.innerHTML = importReviewMarkup(queue.groups);
        rule.innerHTML = '<option value="">选择标准商品</option>' + library.filter(item => item.enabled).map(item =>
            '<option value="' + htmlEscape(item.ruleCode) + '">' + htmlEscape(item.normalizedName + '（' + item.standardUnit + '）')
            + '</option>').join('');
        rule.value = existingRule;
    }

    async function run(work) {
        if (busy) return;
        busy = true;
        controls.forEach(control => { control.disabled = true; });
        feedback.textContent = '';
        try {
            await work();
        } catch (error) {
            feedback.textContent = error.message || '处理失败，请重试。';
        } finally {
            busy = false;
            controls.forEach(control => { control.disabled = false; });
        }
    }

    async function apply(action, reopenId) {
        const recordIds = reopenId ? [reopenId]
            : Array.from(panel.querySelectorAll('[data-review-id]:checked'), input => Number(input.dataset.reviewId));
        if (!recordIds.length) throw new Error('请先勾选购买记录。');
        if (action === 'confirm' && !rule.value) throw new Error('请选择标准商品。');
        const quantity = $('import-review-single-quantity').value;
        const unit = $('import-review-single-unit').value.trim();
        if (action === 'confirm' && quantity && (!Number.isFinite(Number(quantity)) || Number(quantity) <= 0 || !unit)) {
            throw new Error('请填写正数单件含量和单位。');
        }
        const result = await postJson(endpoint, {recordIds, action, ruleCode: rule.value,
            remember: $('import-review-remember').checked, singleQuantity: action === 'confirm' && quantity ? Number(quantity) : null, unit});
        feedback.textContent = (action === 'reopen' ? '已恢复待审核 ' : '处理了 ')
            + result.updated + ' 条购买记录。' + importEstimateSummary(result.feedback);
        try {
            await refresh();
        } catch {
            feedback.textContent += ' 列表刷新失败，可点击刷新审核。';
        }
    }

    panel.addEventListener('click', event => {
        if (busy) return;
        const reopen = event.target.closest('[data-review-reopen-id]')?.dataset?.reviewReopenId;
        if (reopen) return run(() => apply('reopen', Number(reopen)));
        const button = event.target.closest('[data-review-select-group]');
        if (!button) return;
        const inputs = Array.from(button.closest('[data-review-group]').querySelectorAll('[data-review-id]'));
        const select = !inputs.every(input => input.checked);
        inputs.forEach(input => { input.checked = select; });
    });
    $('load-import-reviews').onclick = () => run(refresh);
    showResolved.onchange = () => run(refresh);
    $('import-review-confirm').onclick = () => run(() => apply('confirm'));
    $('import-review-exclude').onclick = () => run(() => apply('exclude'));
}
