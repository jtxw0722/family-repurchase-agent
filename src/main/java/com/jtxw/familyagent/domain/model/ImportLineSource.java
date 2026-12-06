package com.jtxw.familyagent.domain.model;

/**
 * @Author: jtxw
 * @Date: 2026/12/05 12:04:27
 * @Description: 保存导入行的来源信息，原始订单号和商品链接仅供解析和导入服务使用
 */
public record ImportLineSource(int rowNumber, String orderGroup, String orderId, String subOrderId, String productLink,
                               Double purchaseCount, String purchaseUnit, Double sourceProductAmount,
                               Double orderPaidAmount, Double orderShippingFee, String sourceIdentityKey) {
    public ImportLineSource(int rowNumber, String orderGroup, String orderId, String subOrderId, String productLink,
                            Double purchaseCount, String purchaseUnit, Double sourceProductAmount,
                            Double orderPaidAmount, Double orderShippingFee) {
        this(rowNumber, orderGroup, orderId, subOrderId, productLink, purchaseCount, purchaseUnit,
                sourceProductAmount, orderPaidAmount, orderShippingFee, null);
    }
    @Override public String toString() {
        return "ImportLineSource[redacted]";
    }
}
