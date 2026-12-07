// 页面接口及展示常量，不保存用户业务数据。
export const endpoints = {
    compare: '/api/tools/compare-price',
    dashboardPrices: '/api/dashboard/prices',
    dashboardReplenishment: '/api/inventory/replenishment-overview',
    search: '/api/tools/purchase-records/search',
    record: '/api/inventory/record-sample',
    parseOrderImage: '/api/tools/parse-order-image',
    normalization: '/api/tools/normalization-library',
    normalizationLibrary: '/api/tools/normalization-library',
    normalizationDisplayOrder: '/api/tools/normalization-library/display-order',
    ruleCodeSuggestion: '/api/tools/normalization-rule-code-suggestion',
    import: '/api/tools/import-file'
};

export const MODULE_HELP_TEXT = {
    compare: {
        description: '比较当前价格与历史购买价格',
        tips: [
            '选择已有商品，或输入订单中的商品名称。',
            '填写总价、单件规格、购买数量和单位，系统自动计算单价。',
            '遇到赠品、组合装或规格变化时，建议结合购买记录核对。'
        ]
    },
    search: {
        description: '查询历史购买记录',
        tips: [
            '输入商品名称、品牌或关键词，查找相关记录。',
            '可按归属人和购买日期筛选，不填归属人时查询全家庭记录。',
            '比较不同记录的价格前，请先核对规格、数量和单位。'
        ]
    },
    record: {
        description: '记录已购买商品的价格',
        tips: [
            '可以手动填写，也可以选择、拖入或粘贴订单截图进行识别。',
            '核对商品、规格、实付金额和购买数量，先试算，再确认录入。',
            '已上传的订单无需再次录入；提示“可能重复”时，请先核对历史记录。'
        ]
    },
    normalization: {
        description: '维护商品归一化规则与匹配关键词',
        tips: [
            '新增规则，或点击已有规则，维护商品名称、品类和标准单位。',
            '用关键词匹配商品，用排除词避免误匹配。',
            '可按品类筛选规则，并查看各规则的有效样本数量。'
        ]
    },
    import: {
        description: '导入历史订单，保存购买记录',
        tips: [
            '选择 CSV 或 XLSX 订单文件并填写归属人，先解析预览。',
            '修正高亮提示的数据，再勾选需要保存的记录；赠品和疑似重复默认不选。',
            '确认入库只保存勾选的业务数据，原文件及收货、物流信息不留存。'
        ]
    }
};

export const ONLINE_IMPORT_PAGE_SIZE = 50;

export const RULE_CODE_DEBOUNCE_MS = 600;

// 首页和导入抽屉共享公开预设。请求失败时允许下次发送重新加载。
let promptPresets;
export function loadPromptPresets() {
    if (!promptPresets) {
        promptPresets = fetch('/api/assistant/prompt-presets').then(async response => {
            if (!response.ok) throw new Error('提示词预设读取失败');
            const data = await response.json();
            const hasText = value => typeof value === 'string' && value.trim();
            if (!Array.isArray(data.starters) || !data.starters.every(hasText)
                || !['smart','repeat','all','custom'].every(mode => hasText(data.importModes?.[mode]))) {
                throw new Error('提示词预设格式错误');
            }
            return data;
        }).catch(error => {
            promptPresets = null;
            throw error;
        });
    }
    return promptPresets;
}
