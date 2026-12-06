package com.jtxw.familyagent.application;

import com.jtxw.familyagent.common.ClockUtils;
import com.jtxw.familyagent.domain.model.*;
import com.jtxw.familyagent.domain.policy.*;
import com.jtxw.familyagent.infrastructure.importer.*;
import com.jtxw.familyagent.infrastructure.persistence.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.*;

/**
 * @Author: jtxw
 * @Date: 2026/11/15 12:51:46
 * @Description: 在线导入应用服务，本地规则生成只读预览，并在确认时仅保存勾选后的业务字段，不保留上传文件或原文
 */
@Service
public class OnlineOrderImportService {
    /** 文件字节数上限，10 MiB，与截图上传保持相同规模。 */
    public static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
    /** 历史中位数偏差倍数阈值，超出上下三倍范围时默认不勾选。 */
    private static final BigDecimal PRICE_DEVIATION = new BigDecimal("3");
    /** 内存解析器，不创建文件。 */
    private final OnlineOrderFileReader reader;
    /** 复用本地规格解析组件，不调用模型。 */
    private final ProductSpecParser productSpecParser;
    /** 复用主行、续行处理，关闭或未完成交易不纳入待入库列表。 */
    private final ChineseOrderExportRowNormalizer rowNormalizer;
    /** 订单级金额分摊策略，仅在预览内存中执行。 */
    private final OrderAmountAllocationPolicy allocationPolicy;
    /** 支付口径异常识别策略。 */
    private final PaymentAdjustmentPolicy paymentPolicy;
    /** 只读本地规则提供器，每次预览读取一次快照，不使用学习型归一化器。 */
    private final ProductRuleProvider productRuleProvider;
    /** 日期合法性与格式规范化策略。 */
    private final PurchaseTimeNormalizer timeNormalizer;
    /** 用户指定的家庭归属人规范化策略。 */
    private final OwnerNormalizer ownerNormalizer;
    /** 购买记录只读查重及确认后的保存仓储。 */
    private final PurchaseRecordRepository repository;
    /** 读取同单位历史中位数用于预览异常提醒。 */
    private final NormalizationRuleRepository ruleRepository;
    private final OrderImportProvenance provenance;
    private final ReviewItemRepository reviews;
    private final QuantityUnitParser quantityUnitParser;
    private final ImportedProductResolver importedProductResolver;
    private final ImportedPurchaseRefresh purchaseRefresh;

    /** 创建在线导入编排服务；构造阶段不执行解析或数据库写入。 */
    @org.springframework.beans.factory.annotation.Autowired
    public OnlineOrderImportService(OnlineOrderFileReader reader, ProductSpecParser productSpecParser,
            ChineseOrderExportRowNormalizer rowNormalizer, OrderAmountAllocationPolicy allocationPolicy,
            PaymentAdjustmentPolicy paymentPolicy, ProductRuleProvider productRuleProvider,
            PurchaseTimeNormalizer timeNormalizer, OwnerNormalizer ownerNormalizer,
            PurchaseRecordRepository repository, NormalizationRuleRepository ruleRepository,
            OrderImportProvenance provenance, ReviewItemRepository reviews, QuantityUnitParser quantityUnitParser,
            ImportedProductResolver importedProductResolver, ImportedPurchaseRefresh purchaseRefresh) {
        this.reader = reader;
        this.productSpecParser = productSpecParser;
        this.rowNormalizer = rowNormalizer;
        this.allocationPolicy = allocationPolicy;
        this.paymentPolicy = paymentPolicy;
        this.productRuleProvider = productRuleProvider;
        this.timeNormalizer = timeNormalizer;
        this.ownerNormalizer = ownerNormalizer;
        this.repository = repository;
        this.ruleRepository = ruleRepository;
        this.provenance = provenance;
        this.reviews = reviews;
        this.quantityUnitParser = quantityUnitParser;
        this.importedProductResolver = importedProductResolver;
        this.purchaseRefresh = purchaseRefresh;
    }

    public OnlineOrderImportService(OnlineOrderFileReader reader, ProductSpecParser productSpecParser,
            ChineseOrderExportRowNormalizer rowNormalizer, OrderAmountAllocationPolicy allocationPolicy,
            PaymentAdjustmentPolicy paymentPolicy, ProductRuleProvider productRuleProvider,
            PurchaseTimeNormalizer timeNormalizer, OwnerNormalizer ownerNormalizer,
            PurchaseRecordRepository repository, NormalizationRuleRepository ruleRepository,
            OrderImportProvenance provenance, ReviewItemRepository reviews, QuantityUnitParser quantityUnitParser) {
        this(reader, productSpecParser, rowNormalizer, allocationPolicy, paymentPolicy, productRuleProvider, timeNormalizer,
                ownerNormalizer, repository, ruleRepository, provenance, reviews, quantityUnitParser,
                new ImportedProductResolver(productRuleProvider, reviews, productSpecParser), null);
    }

    /**
     * 只在请求内存中解析订单，不初始化数据库、不保存原文件、不返回订单编号或多余列。
     * @param base64 文件内容，最多 10 MiB 解码字节
     * @param format csv 或 xlsx，不接收原文件名
     * @param owner 用户指定归属人，必填，不读取原文件买家或收货人
     * @return 可编辑白名单预览，以及被跳过的未完成交易/空白续行数量
     */
    public Preview preview(String base64, String format, String owner) {
        if (base64 == null || base64.length() > ((MAX_FILE_BYTES + 2) / 3) * 4
                || owner == null || owner.isBlank() || owner.length() > 80) {
            throw new IllegalArgumentException("请选择不超过 10 MB 的订单文件，并填写归属人。");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException exception) {
            throw new IllegalArgumentException("文件内容无法读取，请重新选择文件。");
        }
        if (bytes.length == 0 || bytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("文件大小不符合要求。");
        List<Map<String, String>> source;
        String normalizedOwner = ownerNormalizer.normalize(owner);
        String fileKey;
        try {
            fileKey = OrderImportProvenance.fileKey(OrderImportProvenance.digest(bytes), normalizedOwner, format);
            source = reader.read(bytes, format);
        }
        finally { Arrays.fill(bytes, (byte) 0); }
        List<Map<String, String>> normalized = rowNormalizer.normalize(source);
        // 同一预览使用一致的规则快照，避免逐商品重复读取规则和关键词，也避免中途改规则导致行间口径不一致。
        List<ProductRule> rules = List.copyOf(productRuleProvider.listEnabledRules());
        ProductRuleMatcher ruleMatcher = new ProductRuleMatcher(() -> rules);
        OrderImportMapper mapper = new OrderImportMapper(productSpecParser, ruleMatcher, ownerNormalizer);
        var resolver = importedProductResolver.snapshot();
        List<RawPurchaseRecord> rawRecords = new ArrayList<>();
        List<Map<String, String>> metadata = new ArrayList<>();
        List<OnlineImportRow> result = new ArrayList<>();
        for (Map<String, String> row : normalized) {
            RawPurchaseRecord raw = mapper.map(OrderImportMapper.ImportSchema.CHINESE_ORDER_EXPORT,
                    row, Path.of("online-order.csv"), normalizedOwner);
            if (raw != null) {
                rawRecords.add(raw);
                metadata.add(row);
            }
        }
        List<RawPurchaseRecord> allocated = allocationPolicy.allocate(rawRecords);
        var sources = provenance.sources(fileKey, allocated);
        List<NormalizationLibraryItem> library = ruleRepository.listLibraryItems();
        for (int i = 0; i < allocated.size(); i++) {
            RawPurchaseRecord raw = allocated.get(i);
            Map<String, String> row = metadata.get(i);
            var resolved = resolver.resolve(raw, normalizedOwner);
            var name = resolved.name();
            var payment = paymentPolicy.adjust(raw);
            List<String> warnings = new ArrayList<>();
            String date = normalizeDate(raw.orderTime());
            var quantity = resolver.parseQuantity(raw, name, payment.totalAmount(), quantityUnitParser);
            OnlineImportRow candidate = new OnlineImportRow(Integer.parseInt(row.get("_row")), raw.productName(),
                    name.needReview() ? "" : name.normalizedName(), raw.sku(), payment.totalAmount(), quantity.quantity(),
                    quantity.unit(), normalizePlatform(raw.platform()), date, normalizedOwner, row.get("店铺名称"), false, List.of());
            if (gift(candidate)) warnings.add("赠品或试用商品，默认不勾选");
            String exclusionReason = ImportedProductResolver.exclusionReason(raw.productName(), raw.sku());
            boolean paymentStage = exclusionReason == null && ImportedProductResolver.paymentStage(raw.productName(), raw.sku());
            if (paymentStage) warnings.add(ImportedProductResolver.PAYMENT_STAGE_MESSAGE);
            if (raw.paidAmount() != null && raw.paidAmount() == 0 && !gift(candidate)) warnings.add("零元支付，请核对是否包含购物金或其他抵扣");
            if (raw.specReviewRequired() || quantity.needReview()) warnings.add("规格含量需要核对，特别留意次卡、组合装或包装数量");
            if (payment.reviewRequired() || raw.amountReviewRequired()) warnings.add("支付金额或订单分摊需要核对");
            if (name.needReview()) warnings.add(resolved.candidates().isEmpty()
                    ? "无法识别标准商品，保存后进入审核" : "存在商品候选，需确认实际商品");
            if (resolved.excluded()) warnings.add(exclusionReason + "，保存时自动排除");
            String amountReview = payment.reviewRequired() ? payment.reviewReasonCode()
                    : paymentStage ? ImportedProductResolver.PAYMENT_STAGE_REVIEW : null;
            var data = new OrderImportProvenance.PreviewData(sources.get(i), normalizedOwner, candidate.amount(),
                    raw.paidAmount(), raw.shippingFee(), payment.amountSource(), amountReview,
                    raw.specReviewRequired() ? raw.specReviewReasonCode() : quantity.needReview() ? "QUANTITY_UNIT_PARSE_REVIEW" : null,
                    candidate.quantity(), candidate.unit(), name.targetUnit(), name.normalizedName(), name.matchedRule(),
                    date.isEmpty() || "unknown".equals(candidate.platform()) || "ORDER_IMPORT_PARSE_ERROR".equals(amountReview)
                            ? "PARSE_FAILED" : resolved.kind().name(), date);
            List<String> issues = errors(candidate, data);
            warnings.addAll(issues);
            if (pendingParse(data)) warnings.add("原订单字段解析失败，保存后可在待审核中处理");
            var match = issues.isEmpty() ? duplicate(candidate, data) : OrderImportProvenance.Match.NEW;
            if (match != OrderImportProvenance.Match.NEW) warnings.add("发现相同来源或疑似重复，默认不勾选");
            boolean reviewIntake = issues.isEmpty() && match != OrderImportProvenance.Match.EXACT
                    && (pendingName(data) || pendingParse(data) || data.amountReview() != null || data.specReview() != null
                    || match == OrderImportProvenance.Match.REVIEW || resolved.excluded()
                    || candidate.amount() != null && candidate.amount() == 0);
            if (priceOutlier(candidate, resolved.candidates(), library)) warnings.add("单位价格偏离同单位历史中位数三倍范围，请核对");
            result.add(new OnlineImportRow(candidate.rowNumber(), candidate.productName(), candidate.normalizedName(), candidate.sku(),
                    candidate.amount(), candidate.quantity(), candidate.unit(), candidate.platform(), candidate.purchaseDate(), candidate.owner(),
                    candidate.shopName(), warnings.isEmpty(), List.copyOf(warnings), provenance.sign(data),
                    candidate.amount() == null && data.amountReview() != null,
                    candidate.quantity() == null && data.specReview() != null, data.normalizationStatus(),
                    resolved.candidates(), reviewIntake));
        }
        result.sort(Comparator.comparingInt(OnlineImportRow::rowNumber));
        return new Preview(List.copyOf(result), source.size() - normalized.size());
    }

    /**
     * 确认勾选业务数据；先完整校验，再事务保存。重新检查历史及批内重复，重复行跳过并报告。
     * @param rows 用户编辑后的行，最多 5000 行；只处理 selected 为 true 的行
     * @return 实际保存与跳过重复的行号，无原文及文件信息
     */
    @Transactional
    public CommitResult commit(List<OnlineImportRow> rows) {
        if (rows == null || rows.size() > OnlineOrderFileReader.MAX_ROWS) throw new IllegalArgumentException("提交行数不符合要求。");
        List<OnlineImportRow> selected = rows.stream().filter(Objects::nonNull).filter(OnlineImportRow::selected).toList();
        if (selected.isEmpty()) throw new IllegalArgumentException("请至少勾选一条记录。");
        var data = selected.stream().map(row -> provenance.verify(row.importToken(), row.rowNumber(),
                ownerNormalizer.normalize(row.owner()))).toList();
        for (int i = 0; i < selected.size(); i++) {
            OnlineImportRow row = selected.get(i);
            List<String> issues = errors(row, data.get(i));
            if (!issues.isEmpty()) throw new IllegalArgumentException("第 " + row.rowNumber() + " 行：" + String.join("；", issues));
        }
        provenance.serializeWrites();
        List<Integer> saved = new ArrayList<>();
        List<Integer> skipped = new ArrayList<>();
        var feedback = new ImportFeedback();
        Set<ImportedPurchaseRefresh.Product> affected = new LinkedHashSet<>();
        for (int i = 0; i < selected.size(); i++) {
            OnlineImportRow row = selected.get(i);
            var origin = data.get(i);
            var match = duplicate(row, origin);
            if (match == OrderImportProvenance.Match.EXACT) {
                skipped.add(row.rowNumber());
                continue;
            }
            boolean needsDuplicateReview = match == OrderImportProvenance.Match.REVIEW;
            boolean needsParse = pendingParse(origin);
            boolean needsName = !needsParse && needsNameReview(row, origin);
            boolean needsAmount = origin != null && origin.amountReview() != null
                    && !"ORDER_IMPORT_PARSE_ERROR".equals(origin.amountReview());
            boolean needsSpec = needsSpecReview(row, origin);
            boolean zeroPayment = origin != null && !needsAmount && !needsParse
                    && row.amount() != null && row.amount() == 0;
            var purchase = record(row, origin, needsDuplicateReview);
            long id = repository.save(purchase);
            if (origin != null) {
                provenance.save(id, origin.source(), origin.amountSource(), origin.quantity(), origin.unit(), origin.sourceOrderTime());
            }
            if (needsDuplicateReview) {
                reviews.create(id, "DUPLICATE_ORDER", "缺少可确认的明细身份，疑似重复，需人工复核。");
            }
            if (needsName) {
                reviews.create(id, "PRODUCT_NAME_NORMALIZATION_REVIEW",
                        origin != null && "CANDIDATE".equals(origin.normalizationStatus()) ? "有商品候选，需确认商品身份。" : "标准商品待确认。");
            }
            if (needsParse) reviews.create(id, "ORDER_IMPORT_PARSE_ERROR", "原始订单字段解析失败，需人工核对。");
            if (needsAmount) {
                reviews.create(id, origin.amountReview(), ImportedProductResolver.PAYMENT_STAGE_REVIEW.equals(origin.amountReview())
                        ? ImportedProductResolver.PAYMENT_STAGE_MESSAGE : "导入金额口径需要确认，已保存来源金额。");
            }
            if (needsSpec) {
                reviews.create(id, origin.specReview(), "导入规格无法可靠换算，请核对总含量。");
            }
            if (zeroPayment) reviews.create(id, "ZERO_PAYMENT", "实付金额为零，需确认实际支付口径。");
            boolean automatic = ImportedProductResolver.NON_REPURCHASE.equals(purchase.normalizationRule());
            if (automatic) {
                String reason = origin == null ? exclusionReason(row)
                        : ImportedProductResolver.exclusionReason(origin.source().sourceProductName(), origin.source().sourceSku());
                reviews.recordAutomaticImportExclusion(id, reason == null ? "非家庭复购商品或服务" : reason);
            }
            boolean included = "include".equals(purchase.decision());
            feedback.recordSaved(included, !automatic &&
                    (needsDuplicateReview || needsName || needsParse || needsAmount || needsSpec || zeroPayment));
            if (included) affected.add(new ImportedPurchaseRefresh.Product(purchase.normalizationRule(), purchase.normalizedName()));
            saved.add(row.rowNumber());
        }
        feedback.recordDuplicates(skipped.size());
        if (purchaseRefresh != null) purchaseRefresh.afterCommit(affected, feedback);
        return new CommitResult(List.copyOf(saved), List.copyOf(skipped), feedback);
    }

    /** 根据必要业务字段生成校验说明，不信任客户端 selected 或 warnings 来判定字段是否合法。 */
    private List<String> errors(OnlineImportRow row, OrderImportProvenance.PreviewData data) {
        List<String> issues = new ArrayList<>();
        if (row.rowNumber() <= 0) issues.add("行号无效，请重新解析文件");
        if (data != null && "taobao".equals(normalizePlatform(row.platform()))
                && (Set.of("EXACT", "RULE").contains(data.normalizationStatus())
                || "ALIAS".equals(data.normalizationStatus()) && data.source().sourceIdentityKey() == null)) {
            issues.add("订单预览使用了旧的商品识别规则，请重新解析文件");
        }
        if (blank(row.productName()) && !pendingParse(data) || blank(row.normalizedName()) && data == null) {
            issues.add("请填写商品名称和归一化名称");
        }
        boolean unknownAmount = data != null && data.amountReview() != null && data.amount() == null;
        boolean unknownQuantity = data != null && data.specReview() != null && data.quantity() == null;
        if (row.amount() == null ? !unknownAmount : !Double.isFinite(row.amount()) || row.amount() < 0) {
            issues.add("请填写有效的非负统计金额");
        }
        if (row.quantity() == null ? !unknownQuantity : !Double.isFinite(row.quantity()) || row.quantity() <= 0) {
            issues.add("请填写有效的标准总含量");
        }
        if (blank(row.unit()) || blank(row.owner()) || blank(row.platform()) && !pendingParse(data)) issues.add("请填写单位、平台和归属人");
        if (row.owner() != null && row.owner().length() > 80) issues.add("归属人过长，请精简");
        if (normalizeDate(row.purchaseDate()).isEmpty() && !pendingParse(data)) issues.add("请填写有效的购买日期");
        if (!pendingParse(data) && !Set.of("taobao", "jd", "pdd", "douyin", "offline", "manual").contains(normalizePlatform(row.platform()))) {
            issues.add("请选择有效平台");
        }
        if (Arrays.stream(new String[]{row.productName(), row.normalizedName(), row.sku(), row.unit(), row.owner(), row.shopName()})
                .anyMatch(value -> value != null && value.length() > 500)) issues.add("字段过长，请精简后提交");
        return issues;
    }

    /** 日期仅按源字段解析，缺失或非法时返回空串，绝不默认为今天。 */
    private String normalizeDate(String value) {
        if (blank(value)) return "";
        try { return timeNormalizer.normalizeImportedOrderTime(value); }
        catch (IllegalArgumentException exception) { return ""; }
    }

    private OrderImportProvenance.Match duplicate(OnlineImportRow row, OrderImportProvenance.PreviewData data) {
        var source = data == null ? null : data.source();
        var match = provenance.exactOrOrderMatch(source);
        return match == OrderImportProvenance.Match.NEW && provenance.resemblesHistory(source, record(row, data, false))
                ? OrderImportProvenance.Match.REVIEW : match;
    }

    private boolean pendingName(OrderImportProvenance.PreviewData data) {
        return data != null && ("UNKNOWN".equals(data.normalizationStatus()) || "CANDIDATE".equals(data.normalizationStatus()));
    }

    private boolean pendingParse(OrderImportProvenance.PreviewData data) {
        return data != null && "PARSE_FAILED".equals(data.normalizationStatus());
    }

    private boolean explicitlyExcluded(OrderImportProvenance.PreviewData data) {
        return data != null && "EXCLUDED".equals(data.normalizationStatus());
    }

    private boolean needsNameReview(OnlineImportRow row, OrderImportProvenance.PreviewData data) {
        return data != null && !explicitlyExcluded(data)
                && (pendingName(data) || !Objects.equals(trim(row.normalizedName()), data.normalizedName())
                    || !trim(row.productName()).equals(trim(data.source().sourceProductName()))
                    || !trim(row.sku()).equals(trim(data.source().sourceSku())));
    }

    private boolean needsSpecReview(OnlineImportRow row, OrderImportProvenance.PreviewData data) {
        if (data == null || data.specReview() == null) return false;
        if (row.quantity() == null || Objects.equals(row.quantity(), data.quantity()) && Objects.equals(row.unit(), data.unit())) {
            return true;
        }
        if (data.targetUnit() == null) return "件".equals(trim(row.unit()));
        try {
            InventoryPolicy.convert(BigDecimal.ONE, row.unit(), data.targetUnit(), null);
            return false;
        } catch (IllegalArgumentException incompatible) {
            return true;
        }
    }

    /** 历史中位数只在名称与单位同时一致时参与异常提示，不混用 kg/g 或其他单位。 */
    private boolean priceOutlier(OnlineImportRow row, List<String> candidates, List<NormalizationLibraryItem> library) {
        if (row.amount() == null || row.quantity() == null || row.quantity() <= 0) return false;
        String name = blank(row.normalizedName()) && candidates.size() == 1 ? candidates.get(0) : row.normalizedName();
        return library.stream().filter(item -> Objects.equals(item.normalizedName(), name) && Objects.equals(item.standardUnit(), row.unit()))
                .filter(item -> item.medianUnitPrice() != null && item.medianUnitPrice().signum() > 0).anyMatch(item -> {
                    BigDecimal expected = item.medianUnitPrice().multiply(BigDecimal.valueOf(row.quantity()));
                    BigDecimal amount = BigDecimal.valueOf(row.amount());
                    return amount.compareTo(expected.multiply(PRICE_DEVIATION)) > 0 || amount.multiply(PRICE_DEVIATION).compareTo(expected) < 0;
                });
    }

    /** 赠品按明确名称标记识别，不能仅因零元支付认定赠品。 */
    private boolean gift(OnlineImportRow row) { return (trim(row.productName()) + trim(row.sku())).matches("(?s).*(赠品|试用装|非卖品).*"); }
    private String exclusionReason(OnlineImportRow row) {
        return ImportedProductResolver.exclusionReason(row.productName(), row.sku());
    }
    /** 清理业务文本首尾空白，空值返回空串。 */
    private String trim(String value) { return value == null ? "" : value.trim(); }
    /** 判断必要字段是否缺失。 */
    private boolean blank(String value) { return trim(value).isEmpty(); }
    /** 规范平台，天猫统一归属淘宝。 */
    private String normalizePlatform(String value) {
        return switch (trim(value).toLowerCase(Locale.ROOT)) {
            case "tmall", "天猫", "淘宝", "taobao" -> "taobao";
            case "京东", "jd" -> "jd";
            case "拼多多", "pdd" -> "pdd";
            default -> trim(value).toLowerCase(Locale.ROOT);
        };
    }

    /** 构造白名单购买记录，源文件使用固定来源标记，备注与原文保持为空，零元和赠品排除价格基线。 */
    private PurchaseRecord record(OnlineImportRow row, OrderImportProvenance.PreviewData data, boolean duplicate) {
        Double unitPrice = row.amount() == null || row.quantity() == null ? null
                : BigDecimal.valueOf(row.amount()).divide(BigDecimal.valueOf(row.quantity()), 8, java.math.RoundingMode.HALF_UP).doubleValue();
        String amountSource = data == null || !Objects.equals(data.amount(), row.amount()) ? "online_import_confirmed" : data.amountSource();
        boolean exclude = duplicate || data == null && exclusionReason(row) != null
                || row.amount() == null || row.amount() == 0 || needsSpecReview(row, data)
                || data != null && data.amountReview() != null || explicitlyExcluded(data) || pendingParse(data) || needsNameReview(row, data);
        String title = blank(row.productName()) ? "未识别商品" : trim(row.productName());
        String name = blank(row.normalizedName()) ? title : trim(row.normalizedName());
        boolean autoExcluded = explicitlyExcluded(data) || data == null && exclusionReason(row) != null;
        String rule = autoExcluded ? ImportedProductResolver.NON_REPURCHASE
                : needsNameReview(row, data) || pendingParse(data) ? "legacy_fallback" : data == null ? null : data.ruleCode();
        return new PurchaseRecord(null, null, normalizeDate(row.purchaseDate()), normalizePlatform(row.platform()), ownerNormalizer.normalize(row.owner()),
                title, name, trim(row.sku()), "", "", row.quantity(), trim(row.unit()), row.amount(),
                data == null ? null : data.source().lineProductAmount(), data == null ? null : data.paid(),
                data == null ? null : data.shipping(), amountSource, unitPrice, "CNY", exclude ? "exclude" : "include",
                duplicate, duplicate ? "duplicate" : "unique", "online-import", trim(row.shopName()), null, null, rule, ClockUtils.nowText());
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/15 12:51:46
     * @Description: 在线订单只读预览结果，不包含上传文件元数据
     * @param rows 可编辑业务行
     * @param skippedRows 跳过的非成功交易或空白续行数
     */
    public record Preview(List<OnlineImportRow> rows, int skippedRows) { }

    /**
     * @Author: jtxw
     * @Date: 2026/11/15 12:51:46
     * @Description: 在线确认入库结果，以行号报告保存和重新查重跳过的记录
     * @param savedRows 已保存的行号
     * @param duplicateRows 确认时再次查重跳过的行号
     */
    public record CommitResult(List<Integer> savedRows, List<Integer> duplicateRows, ImportFeedback feedback) {
        public CommitResult(List<Integer> savedRows, List<Integer> duplicateRows) {
            this(savedRows, duplicateRows, null);
        }
    }
}
