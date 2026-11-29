package com.jtxw.familyagent.application;

import com.jtxw.familyagent.domain.model.PriceDecisionResult;
import com.jtxw.familyagent.domain.policy.InventoryPolicy;
import com.jtxw.familyagent.domain.policy.LearningProductNameNormalizer;
import com.jtxw.familyagent.domain.policy.ProductNameNormalizationResult;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/** 使用识别出的截图报价查询本地历史价格，报价不会成为购买样本。 */
@Service
class AssistantScreenshotPriceService {
    private static final MathContext DISPLAY_PRECISION = new MathContext(6, RoundingMode.HALF_UP);

    private final LearningProductNameNormalizer normalizer;
    private final PriceAnalysisApplicationService priceAnalysis;

    AssistantScreenshotPriceService(LearningProductNameNormalizer normalizer,
                                    PriceAnalysisApplicationService priceAnalysis) {
        this.normalizer = normalizer;
        this.priceAnalysis = priceAnalysis;
    }

    String compare(Quote quote) {
        if (quote == null) {
            return "未能从截图提取比价信息。请重新上传商品或结算截图，或直接输入商品名称、当前总价和总规格。";
        }
        Double checkoutPrice = positive(quote.checkoutPrice()) ? quote.checkoutPrice() : null;
        Double offerPrice = positive(quote.offerPrice()) ? quote.offerPrice() : null;
        Double primaryPrice = checkoutPrice != null ? checkoutPrice : offerPrice;

        List<String> missing = new ArrayList<>();
        if (blank(quote.productName())) { missing.add("商品名称"); }
        if (quote.priceAmbiguous() || primaryPrice == null) { missing.add("要比较的当前总价"); }
        if (!positive(quote.quantity()) || blank(quote.unit())) { missing.add("该价格对应的总数量和单位"); }
        if (!missing.isEmpty()) {
            return "截图比价还需要确认" + String.join("、", missing)
                    + "。请重新发送截图并补充这些信息，也可以直接输入商品、总价和总规格。";
        }

        ProductNameNormalizationResult normalization = normalizer.normalize(quote.productName(), quote.sku());
        boolean matched = !normalization.needReview() && !blank(normalization.normalizedName())
                && !blank(normalization.targetUnit());
        String unit = quote.unit().strip();
        double quantity = quote.quantity();
        boolean comparableUnit = matched;
        if (comparableUnit) {
            try {
                quantity = InventoryPolicy.convert(BigDecimal.valueOf(quantity), unit, normalization.targetUnit(), null)
                        .doubleValue();
                unit = normalization.targetUnit();
            } catch (IllegalArgumentException exception) {
                comparableUnit = false;
            }
        }

        StringBuilder reply = new StringBuilder("**截图比价**\n\n- 商品：").append(markdown(quote.productName()));
        if (!blank(quote.sku())) {
            reply.append("\n- 规格：").append(markdown(quote.sku()));
        }
        if (matched) {
            reply.append("\n- 归一化商品：").append(markdown(normalization.normalizedName()));
        }
        if (!positive(quantity) || !positive(primaryPrice / quantity)
                || (offerPrice != null && !positive(offerPrice / quantity))) {
            return "截图中的总价或总数量超出可比较范围。请核对后直接输入商品、总价和总规格。";
        }
        String primaryLabel = checkoutPrice == null ? "商品页报价" : "结算区显示价";
        reply.append(quoteLine(primaryLabel, primaryPrice, quantity, unit));
        boolean hasAlternative = checkoutPrice != null && offerPrice != null && !offerPrice.equals(checkoutPrice);
        if (hasAlternative) {
            reply.append(quoteLine("商品页另显示报价", offerPrice, quantity, unit));
        }
        reply.append("\n\n页面报价以实际可支付金额为准。");

        if (!matched) {
            return reply.append("\n\n规则库未能确认对应的标准商品。请补充完整商品名或直接输入规则库中的标准商品名。").toString();
        }
        if (!comparableUnit) {
            return reply.append("\n\n历史参考单位为 **").append(markdown(normalization.targetUnit()))
                    .append("**。请补充可按该单位核算的总规格，以便查询可比样本。").toString();
        }

        List<PriceDecisionResult> comparisons = priceAnalysis.compareNormalizedQuotes(quote.productName(),
                normalization.normalizedName(), quantity, unit,
                hasAlternative ? List.of(primaryPrice, offerPrice) : List.of(primaryPrice));
        PriceDecisionResult result = comparisons.get(0);
        if (result.sampleSize() == 0) {
            return reply.append("\n\n暂无同归一化商品、同单位的历史记录，无法判断是否划算。").toString();
        }
        reply.append("\n\n**价格判断：").append(result.decisionText()).append("**（按").append(primaryLabel).append("）")
                .append("\n\n- 历史最低 **").append(unitPrice(result.historicalMin(), unit))
                .append("**，历史中位 **").append(unitPrice(result.historicalMedian(), unit))
                .append("**，共 ").append(result.sampleSize()).append(" 条参考记录。");
        if (hasAlternative) {
            reply.append("\n- 如果商品页报价可用，价格判断为 **").append(comparisons.get(1).decisionText()).append("**。");
        }
        result.warnings().forEach(warning -> reply.append("\n- ").append(markdown(warning)));
        return reply.append("\n\n历史参考按同归一化商品和同单位统计，品牌、材质和 SKU 仍需核对。").toString();
    }

    private String quoteLine(String label, double price, double quantity, String unit) {
        return "\n- %s：**%s 元** ÷ %s %s ≈ **%s**".formatted(label,
                BigDecimal.valueOf(price).setScale(2, RoundingMode.HALF_UP).toPlainString(),
                BigDecimal.valueOf(quantity).stripTrailingZeros().toPlainString(), markdown(unit),
                unitPrice(price / quantity, unit));
    }

    private String unitPrice(double price, String unit) {
        return BigDecimal.valueOf(price).round(DISPLAY_PRECISION).stripTrailingZeros().toPlainString()
                + " 元/" + markdown(unit);
    }

    private static boolean positive(Double value) {
        return value != null && Double.isFinite(value) && value > 0;
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    private static String markdown(String text) {
        return text.strip().replaceAll("\\s+", " ").replaceAll("([\\\\`*_{}\\[\\]()#<>|~&])", "\\\\$1");
    }

    record Quote(String productName, String sku, Double quantity, String unit, Double checkoutPrice,
                 Double offerPrice, boolean priceAmbiguous) {
    }
}
