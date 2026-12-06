package com.jtxw.familyagent.domain.model;

import java.util.List;

/**
 * @Author: jtxw
 * @Date: 2026/11/15 12:51:46
 * @Description: 在线订单预览及确认的字段白名单，不包含文件名、订单号、地址、电话、物流或原始行文本
 * @param rowNumber 文件行号，仅用于预览定位，不保存
 * @param productName 商品名称，必填
 * @param normalizedName 归一化名称，允许用户修正
 * @param sku 商品规格，允许为空
 * @param amount 当前商品行统计金额，单位元，允许零元赠品
 * @param quantity 标准总含量，不是购买件数，必须大于零
 * @param unit 总含量计量单位，必填
 * @param platform 平台标识，必填
 * @param purchaseDate 购买日期或时间，必填
 * @param owner 用户指定的家庭归属人，不从收货人字段提取
 * @param shopName 店铺名，允许为空
 * @param selected 是否勾选，默认仅勾选无异常且非赠品、非重复行
 * @param warnings 当前校验提示，确认入库时不信任客户端的提示
 * @param importToken 服务端签发的来源凭据，确认时原样提交
 * @param amountPending 预览允许保留待复核的空金额
 * @param quantityPending 预览允许保留待复核的空含量
 */
public record OnlineImportRow(int rowNumber, String productName, String normalizedName, String sku,
                             Double amount, Double quantity, String unit, String platform,
                             String purchaseDate, String owner, String shopName,
                             boolean selected, List<String> warnings, String importToken,
                             boolean amountPending, boolean quantityPending, String normalizationStatus,
                             List<String> candidates, boolean reviewIntake) {
    public OnlineImportRow(int rowNumber, String productName, String normalizedName, String sku,
                           Double amount, Double quantity, String unit, String platform, String purchaseDate, String owner,
                           String shopName, boolean selected, List<String> warnings, String importToken,
                           boolean amountPending, boolean quantityPending) {
        this(rowNumber, productName, normalizedName, sku, amount, quantity, unit, platform, purchaseDate, owner, shopName,
                selected, warnings, importToken, amountPending, quantityPending, null, List.of(), false);
    }
    public OnlineImportRow(int rowNumber, String productName, String normalizedName, String sku,
                           Double amount, Double quantity, String unit, String platform, String purchaseDate, String owner,
                           String shopName, boolean selected, List<String> warnings, String importToken) {
        this(rowNumber, productName, normalizedName, sku, amount, quantity, unit, platform, purchaseDate, owner, shopName,
                selected, warnings, importToken, false, false);
    }

    public OnlineImportRow(int rowNumber, String productName, String normalizedName, String sku,
                           Double amount, Double quantity, String unit, String platform,
                           String purchaseDate, String owner, String shopName, boolean selected, List<String> warnings) {
        this(rowNumber, productName, normalizedName, sku, amount, quantity, unit, platform,
                purchaseDate, owner, shopName, selected, warnings, null);
    }

    @Override public String toString() {
        return "OnlineImportRow[rowNumber=" + rowNumber + "]";
    }
}
