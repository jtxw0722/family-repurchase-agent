package com.jtxw.familyagent.application;

import com.jtxw.familyagent.domain.model.RawPurchaseRecord;
import com.jtxw.familyagent.domain.model.SourceProductIdentity;
import com.jtxw.familyagent.domain.policy.*;
import com.jtxw.familyagent.infrastructure.persistence.ReviewItemRepository;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

/**
 * @Author: jtxw
 * @Date: 2026/12/05 14:40:38
 * @Description: 匹配导入商品与已确认的别名，识别需审核或排除的明细
 */
@Service
public class ImportedProductResolver {
    public static final String CONFIRMED_ALIAS = "import_confirmed_identity_v2";
    private static final String LEGACY_ALIAS = "import_confirmed_identity_v1";
    public static final String NON_REPURCHASE = "import_non_repurchase";
    public static final String PAYMENT_STAGE_REVIEW = "ORDER_PAYMENT_STAGE_REVIEW";
    public static final String PAYMENT_STAGE_MESSAGE = "标题或规格包含定金、尾款文案，请核对是否为完整、有效的实物购买及统计金额。";
    private static final Pattern NON_GOODS = Pattern.compile(
            "酒店(?:住宿|预订|代订)|电影票|火车票|飞机票|赠品|试用装|非卖品|补差价|邮费|礼品卡|充值|虚拟权益|会员权益");
    private static final Pattern APPAREL = Pattern.compile(
            "(?i)t恤|衬衫|裤子|牛仔裤|短裤|长裤|休闲裤|运动裤|西裤|卫裤|连衣裙|半身裙|裙子|羽绒服|"
                    + "外套|夹克|风衣|毛衣|针织衫|保暖内衣|内衣|内裤|袜子|棉袜|连裤袜|睡衣|家居服|"
                    + "打底衫|开衫|防晒衣|西装|卫衣|冲锋衣|旗袍|汉服|瑜伽服|运动服|马甲");
    private static final Pattern APPAREL_CONTEXT_EXCEPTION = Pattern.compile(
            "洗衣液|洗衣凝珠|洗衣粉|衣物护理|衣物除菌|清洗剂|清洁剂|衣架|衣柜|晾衣|衣夹|收纳|挂衣"
                    + "|鞋柜|女鞋|男鞋|跑鞋|运动鞋|帆布鞋|拖鞋|鞋垫|女包|男包|背包|挎包|手提包|托特包"
                    + "|首饰|耳饰|项链|手链|家纺|床上用品|四件套|被套|床单|枕套|窗帘|靠垫|抱枕|沙发|地毯"
                    + "|马甲袋|垃圾袋|保护套|手机壳|坐垫"
                    + "|宠物(?:服装|衣服)|布料|缝纫|纸样|补丁");
    private static final Pattern PAYMENT_STAGE = Pattern.compile("定金|尾款");
    private static final Map<String, Set<String>> GENERIC_TITLES = Map.of(
            "cat_litter", Set.of("猫砂", "猫沙"),
            "cat_food", Set.of("猫粮"),
            "tissue", Set.of("纸巾", "抽纸", "面巾纸", "挂抽"),
            "laundry_detergent", Set.of("洗衣液"));
    private static final Set<String> NO_VARIANT = Set.of("", "暂无", "无", "-", "默认", "默认规格", "默认款", "无规格");
    private static final Pattern PACKAGE_SIZE = Pattern.compile(
            "(?iu)\\d+(?:[.．]\\d+)?\\s*(?:kg|ml|g|L|公斤|千克|斤|克|毫升|升|片|抽|条|包|袋|箱|盒|瓶|件|提)");
    private static final Pattern PACKAGE_SEPARATOR = Pattern.compile("[\\s×xX*+＋/／()（）【】\\-]+");
    private final ProductRuleProvider rules;
    private final ReviewItemRepository reviews;
    private final ProductSpecParser specs;

    public ImportedProductResolver(ProductRuleProvider rules, ReviewItemRepository reviews, ProductSpecParser specs) {
        this.rules = rules;
        this.reviews = reviews;
        this.specs = specs;
    }

    public Snapshot snapshot() {
        return new Snapshot(rules.listEnabledRules(), reviews.confirmedImportAliases(CONFIRMED_ALIAS, LEGACY_ALIAS), specs);
    }

    public static Identity identity(String owner, String platform, String sourceIdentityKey) {
        return new Identity(clean(owner).toLowerCase(Locale.ROOT), clean(platform).toLowerCase(Locale.ROOT), sourceIdentityKey);
    }

    private static Labels labels(String owner, String platform, String title, String sku) {
        var scope = identity(owner, platform, null);
        return new Labels(scope.owner(), scope.platform(), clean(title), clean(sku));
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    public record Identity(String owner, String platform, String sourceIdentityKey) {
        public boolean reusable() {
            return !owner.isBlank() && platform.equals("taobao") && SourceProductIdentity.hasVariant(sourceIdentityKey);
        }
    }

    private record Labels(String owner, String platform, String title, String sku) { }

    public static String exclusionReason(String title, String sku) {
        String text = clean(title) + " " + clean(sku);
        if (APPAREL.matcher(text).find() && !APPAREL_CONTEXT_EXCEPTION.matcher(text).find()) return "服饰类商品";
        return NON_GOODS.matcher(text).find() ? "非家庭复购商品或服务" : null;
    }

    public static boolean paymentStage(String title, String sku) {
        return PAYMENT_STAGE.matcher(clean(title) + " " + clean(sku)).find();
    }

    public enum Kind { EXACT, ALIAS, RULE, CANDIDATE, UNKNOWN, EXCLUDED }

    public record Match(ProductNameNormalizationResult name, Kind kind, List<String> candidates) {
        public boolean excluded() { return kind == Kind.EXCLUDED; }
    }

    public static final class Snapshot {
        private final List<ProductRule> rules;
        private final Map<Identity, Set<String>> learned = new HashMap<>();
        private final Map<Labels, Set<String>> historicalCandidates = new HashMap<>();
        private final ProductNameNormalizer legacy;
        private final ProductSpecParser specs;

        Snapshot(List<ProductRule> rules, List<ReviewItemRepository.ConfirmedImportAlias> aliases, ProductSpecParser specs) {
            this.rules = List.copyOf(rules);
            this.specs = specs;
            legacy = new ProductNameNormalizer(new ProductNormalizer(new ProductRuleMatcher(() -> this.rules)));
            for (var alias : aliases) {
                if (rule(alias.ruleCode()).isEmpty()) continue;
                var identity = identity(alias.owner(), alias.platform(), alias.sourceIdentityKey());
                if (identity.reusable()) {
                    learned.computeIfAbsent(identity, ignored -> new LinkedHashSet<>()).add(alias.ruleCode());
                } else {
                    var labels = labels(alias.owner(), alias.platform(), alias.title(), alias.sku());
                    historicalCandidates.computeIfAbsent(labels, ignored -> new LinkedHashSet<>()).add(alias.ruleCode());
                }
            }
        }

        public Optional<ProductRule> rule(String code) {
            return rules.stream().filter(rule -> rule.id().equals(code)).findFirst();
        }

        public Match resolve(RawPurchaseRecord raw, String owner) {
            return resolve(raw.productName(), raw.sku(), owner, raw.platform(),
                    raw.importSource() == null ? null : raw.importSource().sourceIdentityKey());
        }

        public Match resolve(String title, String sku, String owner, String platform, String sourceIdentityKey) {
            var key = labels(owner, platform, title, sku);
            String text = key.title() + " " + key.sku();
            if (exclusionReason(key.title(), key.sku()) != null) {
                return new Match(new ProductNameNormalizationResult(key.title(), null, 1, NON_REPURCHASE, false),
                        Kind.EXCLUDED, List.of());
            }
            var exact = rules.stream().filter(r -> r.normalizedName().equals(key.title()) || r.id().equals(key.title())).toList();
            var identity = identity(owner, platform, sourceIdentityKey);
            var bound = learned.getOrDefault(identity, Set.of()).stream().flatMap(code -> rule(code).stream()).toList();
            boolean paymentStage = paymentStage(key.title(), key.sku());
            if (bound.size() == 1 && !paymentStage) return matched(bound.get(0), Kind.ALIAS);
            var candidates = rules.stream()
                    .filter(r -> r.excludeKeywords().stream().noneMatch(text::contains))
                    .filter(r -> r.includeKeywords().stream().anyMatch(text::contains)).toList();
            var history = historicalCandidates.getOrDefault(key, Set.of()).stream().flatMap(code -> rule(code).stream()).toList();
            // Marketplace titles and catalog keywords describe a product, but do not identify a listing or variant.
            boolean candidateOnly = paymentStage || Set.of("taobao", "unknown", "").contains(key.platform()) || !history.isEmpty();
            if (candidateOnly || exact.size() > 1 || bound.size() > 1 || candidates.size() > 1) {
                var suggestions = java.util.stream.Stream.of(exact, bound, history, candidates).flatMap(List::stream)
                        .map(ProductRule::normalizedName).distinct().toList();
                if (!suggestions.isEmpty()) return pending(key.title(), suggestions);
            }
            if (!candidateOnly && exact.size() == 1 && !needsAttributeReview(exact.get(0), key)) {
                return matched(exact.get(0), Kind.EXACT);
            }
            if (candidates.size() == 1) {
                var rule = candidates.get(0);
                if (needsAttributeReview(rule, key)) return pending(key.title(), List.of(rule.normalizedName()));
                return matched(rule, Kind.RULE);
            }
            if (exact.size() == 1) return pending(key.title(), List.of(exact.get(0).normalizedName()));
            var suggestion = legacy.normalize(key.title(), key.sku());
            return pending(key.title(), suggestion.needReview() ? List.of() : List.of(suggestion.normalizedName()));
        }

        public QuantityUnitParseResult parseQuantity(RawPurchaseRecord raw, ProductNameNormalizationResult name,
                Double price, QuantityUnitParser quantities) {
            var original = quantities.parseImported(raw, name, price);
            if (!original.needReview() || name.needReview() || raw.specReviewRequired()
                    || raw.importSource() == null || !"件".equals(raw.unit())) return original;
            Double pieces = raw.importSource().purchaseCount();
            var resolved = rule(name.matchedRule());
            if (pieces == null || pieces <= 0 || !Double.isFinite(pieces) || resolved.isEmpty()) return original;
            var spec = specs.parseForImport(raw.sku(), raw.productName(), ProductRuleMatchResult.matched(resolved.get(), raw.productName()));
            if (!spec.parsed() || spec.reviewRequired()) return original;
            try {
                double unitSize = InventoryPolicy.convert(java.math.BigDecimal.valueOf(spec.quantity()), spec.unit(),
                        resolved.get().standardUnit(), null).doubleValue();
                double total = unitSize * pieces;
                if (!Double.isFinite(total) || total <= 0) return original;
                return new QuantityUnitParseResult(total, resolved.get().standardUnit(), price == null ? null : price / total,
                        1D, "confirmed product rule and source specification", false);
            } catch (IllegalArgumentException incompatibleUnit) {
                return original;
            }
        }

        private boolean needsAttributeReview(ProductRule rule, Labels identity) {
            Set<String> genericTitles = GENERIC_TITLES.get(rule.id());
            if (genericTitles == null) return false;
            // A broad catalog rule can suggest a product, but a brand, formula, model or material may change consumption.
            String coreTitle = removePackaging(identity.title());
            boolean genericTitle = genericTitles.contains(coreTitle) || rule.id().equals(identity.title());
            return !genericTitle || (!NO_VARIANT.contains(identity.sku()) && !removePackaging(identity.sku()).isEmpty());
        }

        private String removePackaging(String text) {
            return PACKAGE_SEPARATOR.matcher(PACKAGE_SIZE.matcher(text).replaceAll("")).replaceAll("");
        }

        private Match matched(ProductRule rule, Kind kind) {
            return new Match(new ProductNameNormalizationResult(rule.normalizedName(), rule.standardUnit(), 1, rule.id(), false),
                    kind, List.of(rule.normalizedName()));
        }

        private Match pending(String title, List<String> candidates) {
            return new Match(new ProductNameNormalizationResult(title.isBlank() ? "未识别商品" : title, null, 0.5,
                    "legacy_fallback", true), candidates.isEmpty() ? Kind.UNKNOWN : Kind.CANDIDATE, candidates);
        }
    }
}
