"use strict";

const assert = require('node:assert/strict');
const test = require('node:test');
const vm = require('node:vm');
const {read} = require('./helpers/frontend-source.cjs');

function harness() {
    const nodes = new Map();
    const requests = [];
    const inputs = [{checked:false,dataset:{reviewId:'1'}},{checked:false,dataset:{reviewId:'2'}},{checked:false,dataset:{reviewId:'3'}}];
    const panel = {querySelectorAll(){return inputs.filter(input=>input.checked);},
        addEventListener(type,callback){this[type]=callback;}};
    nodes.set('import-review-list',panel);
    const get = id => {
        if (!nodes.has(id)) nodes.set(id,{value:'',checked:false});
        return nodes.get(id);
    };
    const sample = [{rows:[{id:1,title:'<img>',sku:'2kg',sourceBatch:'batch',sourceRow:5,historicalPurchases:2,
        pendingReasons:'ORDER_IMPORT_PARSE_ERROR'}],candidates:['标准商品']},
        {rows:[{id:4,title:'冬季外套',sku:'L',sourceBatch:'batch',sourceRow:7,historicalPurchases:1,
            decision:'exclude',exclusionMode:'automatic',exclusionReason:'服饰类商品',pieces:1,
            sourcePurchaseDate:'2026-11-01',sourceProductAmount:25,sourceOrderPaid:40}],candidates:[]}];
    const runtime = vm.createContext({
        $:get, htmlEscape:value=>String(value).replace(/</g,'&lt;'), formatQuantity:value=>value, importEstimateSummary:()=>'',
        getJson:async url=>url.includes('normalization-library') ? [{enabled:true,ruleCode:'test',normalizedName:'标准商品',standardUnit:'kg'}]
            : {groups:sample,counts:{total:3,confirmed:0,excluded:0,pending:3}},
        postJson:async (url,payload)=>{requests.push({url,payload});return {updated:payload.recordIds.length};}
    });
    const script=read('js/import-review.js').replace(/^import .*;\r?\n/gm,'').replace(/^export /gm,'');
    vm.runInContext(script+'\ninitImportReview();',runtime);
    const selectGroup = group => panel.click({target:{closest:()=>({closest:()=>({querySelectorAll:()=>group})})}});
    const reopen = id => panel.click({target:{closest:selector => selector === '[data-review-reopen-id]'
        ? {dataset:{reviewReopenId:String(id)}} : null}});
    return {get,panel,inputs,requests,selectGroup,reopen};
}

test('导入审核显示来源和本地化原因，确认只提交当前组所选 ID', async()=>{
    const h=harness();
    await h.get('load-import-reviews').onclick();
    assert.match(h.panel.innerHTML,/&lt;img>/);
    assert.doesNotMatch(h.panel.innerHTML,/<img>/);
    assert.match(h.panel.innerHTML,/batch 第 5 行/);
    assert.match(h.panel.innerHTML,/原始字段解析失败/);
    h.selectGroup(h.inputs.slice(0,2));
    h.get('import-review-rule').value='test';
    await h.get('import-review-confirm').onclick();
    assert.deepEqual(Array.from(h.requests[0].payload.recordIds),[1,2]);
    assert.equal(h.requests[0].payload.action,'confirm');
});

test('排除可一次处理多个审核组，重复点击组按钮可以取消该组选择', async()=>{
    const h=harness();
    h.selectGroup(h.inputs.slice(0,2));
    h.selectGroup(h.inputs.slice(2));
    h.selectGroup(h.inputs.slice(0,2));
    await h.get('import-review-exclude').onclick();
    assert.deepEqual(Array.from(h.requests[0].payload.recordIds),[3]);
    assert.equal(h.requests[0].payload.action,'exclude');
});

test('已排除记录显示原因和原始金额，撤销仅提交对应明细 ID', async()=>{
    const h=harness();
    h.get('import-review-show-resolved').checked=true;
    await h.get('import-review-show-resolved').onchange();
    assert.match(h.panel.innerHTML,/已排除（自动） · 服饰类商品/);
    assert.match(h.panel.innerHTML,/商品单件 ¥25 \/ 整单实付 ¥40/);
    assert.match(h.panel.innerHTML,/2026-11-01/);
    assert.match(h.panel.innerHTML,/batch 第 7 行/);
    assert.doesNotMatch(h.panel.innerHTML,/data-review-id="4"/);
    await h.reopen(4);
    assert.deepEqual(Array.from(h.requests[0].payload.recordIds),[4]);
    assert.equal(h.requests[0].payload.action,'reopen');
    assert.match(h.get('import-review-feedback').textContent,/已恢复待审核 1 条/);
});
