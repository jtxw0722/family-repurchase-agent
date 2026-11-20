package com.jtxw.familyagent.domain.model;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * @Author: jtxw
 * @Date: 2026/11/19 20:17:19
 * @Description: 单个归一化商品的只读库存查询结果，供外部工具展示余量和补货预测
 *
 * @param normalizedName 规则库中的归一化商品名称，非空
 * @param tracked 是否存在库存档案；为 false 时数量和预测日期为空
 * @param estimatedQuantity 今日预计库存，以 unit 计量；无法估算时为空，确认无库存时可为零
 * @param unit 展示计量单位；单位不兼容时采用库存原单位，未配置时为空
 * @param remainingDays 剩余完整自然日数，不小于零，无法预测时为空
 * @param depletionDate 预计耗尽的上海自然日，无法预测时为空
 * @param reminderDate 根据提前量计算的上海提醒日，无法预测时为空
 * @param status 库存模块给出的中文状态，非空
 * @param estimateSource 选择的消耗来源 AUTO 或 MANUAL，无档案时为空
 * @param estimatePending 是否因缺少可靠的历史消耗速度而等待估算，无档案时为 false
 * @param snoozedUntil 提醒延后至的上海自然日，未设置时为空
 */
public record InventoryLookupResult(String normalizedName, boolean tracked, BigDecimal estimatedQuantity,
                                    String unit, BigDecimal remainingDays, LocalDate depletionDate,
                                    LocalDate reminderDate, String status, String estimateSource,
                                    boolean estimatePending, LocalDate snoozedUntil) {
}
