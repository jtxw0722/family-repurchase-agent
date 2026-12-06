package com.jtxw.familyagent.application;

import com.jtxw.familyagent.domain.model.ImportFeedback;
import com.jtxw.familyagent.domain.policy.*;
import com.jtxw.familyagent.infrastructure.persistence.OrderImportProvenance;
import com.jtxw.familyagent.infrastructure.persistence.PurchaseRecordRepository;
import com.jtxw.familyagent.infrastructure.persistence.ReviewItemRepository;
import com.jtxw.familyagent.infrastructure.persistence.ReviewItemRepository.ImportReviewRow;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;

/**
 * @Author: jtxw
 * @Date: 2026/12/06 11:05:33
 * @Description: 处理导入明细的审核确认、排除和撤销排除
 */
@Service
public class ImportReviewService {
    private static final Set<String> NORMALIZATION_REASONS = Set.of(
            "PRODUCT_NAME_NORMALIZATION_REVIEW", "QUANTITY_UNIT_PARSE_REVIEW", ReviewItemRepository.IMPORT_AUTOMATIC_EXCLUSION);
    private final ReviewItemRepository reviews;
    private final PurchaseRecordRepository purchases;
    private final ImportedProductResolver resolver;
    private final OrderImportProvenance provenance;
    private final ProductSpecParser specs;
    private final QuantityUnitParser quantities;
    private final UnitPriceCalculator prices;
    private final ImportedPurchaseRefresh purchaseRefresh;

    public ImportReviewService(ReviewItemRepository reviews, PurchaseRecordRepository purchases,
            ImportedProductResolver resolver, OrderImportProvenance provenance, ProductSpecParser specs,
            QuantityUnitParser quantities, UnitPriceCalculator prices, ImportedPurchaseRefresh purchaseRefresh) {
        this.reviews = reviews;
        this.purchases = purchases;
        this.resolver = resolver;
        this.provenance = provenance;
        this.specs = specs;
        this.quantities = quantities;
        this.prices = prices;
        this.purchaseRefresh = purchaseRefresh;
    }

    @Transactional(readOnly = true)
    public Queue queue(boolean includeResolved) {
        var all = reviews.importReviewRows(true);
        var rules = resolver.snapshot();
        var groups = new LinkedHashMap<Object, List<ImportReviewRow>>();
        for (var row : all) {
            if (includeResolved || row.pendingReasons() != null) {
                var key = identity(row);
                groups.computeIfAbsent(key.reusable() ? key : row.id(), ignored -> new ArrayList<>()).add(row);
            }
        }
        return new Queue(groups.values().stream().map(rows -> {
            var first = rows.get(0);
            var match = rules.resolve(first.title(), first.sku(), first.owner(), first.platform(), first.sourceIdentityKey());
            return new Group(rows, match.candidates(), match.kind().name());
        }).toList(), counts(all));
    }

    @Transactional
    public Result apply(Command command) {
        if (command == null || command.recordIds() == null || command.recordIds().isEmpty()
                || command.recordIds().size() > 5000 || command.recordIds().stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("请选择待审核明细");
        }
        Set<Long> selected = new LinkedHashSet<>(command.recordIds());
        boolean reopen = "reopen".equals(command.action());
        boolean exclude = "exclude".equals(command.action());
        if (!reopen && !exclude && !"confirm".equals(command.action())) {
            throw new IllegalArgumentException("请选择确认、排除或撤销排除");
        }
        provenance.serializeWrites();
        var all = reviews.importReviewRows(true);
        var rows = all.stream().filter(row -> selected.contains(row.id())).toList();
        if (rows.size() != selected.size()) throw new IllegalArgumentException("部分明细不在导入审核范围");
        if (reopen) return reopen(rows);
        if (!exclude && rows.size() > 1) {
            var identity = identity(rows.get(0));
            if (!identity.reusable() || rows.stream().anyMatch(row -> !identity.equals(identity(row)))) {
                throw new IllegalArgumentException("批量确认只能处理同归属、同平台且来源商品和变体可核实一致的明细");
            }
        }

        var rule = exclude ? null : resolver.snapshot().rule(command.ruleCode())
                .orElseThrow(() -> new IllegalArgumentException("请选择已启用的标准商品"));
        int updated = 0;
        Set<ImportedPurchaseRefresh.Product> affected = new LinkedHashSet<>();
        for (var row : rows) {
            boolean pending = row.pendingReasons() != null;
            // Single rows can be corrected after bulk processing. A retry of the same action is a no-op.
            if (exclude) {
                if (!pending && "exclude".equals(row.decision())) continue;
                purchases.updateDecision(row.id(), "exclude");
                if (reviews.resolveImported(row.id(), true, "人工审核排除") == 0) {
                    reviews.create(row.id(), "PRODUCT_NAME_NORMALIZATION_REVIEW", "人工审核排除");
                    reviews.resolveImported(row.id(), true, "人工审核排除");
                }
            } else {
                if (!confirm(row, rule, command, pending)) continue;
                affected.add(new ImportedPurchaseRefresh.Product(rule.id(), rule.normalizedName()));
            }
            if ("include".equals(row.decision())) {
                affected.add(new ImportedPurchaseRefresh.Product(row.ruleCode(), row.normalizedName()));
            }
            updated++;
        }
        var feedback = new ImportFeedback();
        purchaseRefresh.afterCommit(affected, feedback);
        return new Result(updated, counts(reviews.importReviewRows(true)), feedback);
    }

    private Result reopen(List<ImportReviewRow> rows) {
        int updated = 0;
        for (var row : rows) {
            if (row.sourceBatch() == null) throw new IllegalArgumentException("导入来源已不存在，无法撤销排除");
            if (row.reopened() && "exclude".equals(row.decision())) continue;
            if (row.pendingReasons() != null || !"exclude".equals(row.decision())) {
                throw new IllegalArgumentException("只有已排除的导入明细可以撤销排除");
            }
            reviews.reopenImported(row.id(), "已撤销排除，重新确认标准商品和原始规格。");
            if (ImportedProductResolver.paymentStage(row.title(), row.sku())) {
                reviews.createImportReviewIfMissing(row.id(), ImportedProductResolver.PAYMENT_STAGE_REVIEW,
                        ImportedProductResolver.PAYMENT_STAGE_MESSAGE);
            }
            updated++;
        }
        return new Result(updated, counts(reviews.importReviewRows(true)), new ImportFeedback());
    }

    private boolean confirm(ImportReviewRow row, ProductRule rule, Command command, boolean pending) {
        if (!pending && "exclude".equals(row.decision())) {
            throw new IllegalArgumentException("请先撤销排除，再重新确认商品");
        }
        boolean sameRule = !pending && Objects.equals(row.ruleCode(), rule.id()) && "include".equals(row.decision());
        if (sameRule && command.singleQuantity() == null) return false;
        var record = purchases.findById(row.id()).orElseThrow();
        if (record.duplicate() || !"unique".equals(record.dedupeStatus()) || row.amount() == null || row.amount() <= 0
                || row.purchaseDate() == null || row.purchaseDate().isBlank()
                || row.platform() == null || row.platform().isBlank() || "unknown".equals(row.platform())) {
            throw new IllegalArgumentException("明细 " + row.id() + " 的金额、日期、平台或重复状态仍需先确认");
        }
        if (row.blockedByExcludedIssue() || (pending && Arrays.stream(row.pendingReasons().split(","))
                .anyMatch(reason -> !NORMALIZATION_REASONS.contains(reason)))) {
            throw new IllegalArgumentException("明细 " + row.id() + " 仍有金额、重复或解析事项待核对，可单独排除");
        }
        BigDecimal total = quantity(row, rule, command);
        if (total.signum() <= 0) throw new IllegalArgumentException("明细 " + row.id() + " 的标准总含量必须大于零");
        if (sameRule && row.quantity() != null && Objects.equals(row.unit(), rule.standardUnit())
                && total.compareTo(BigDecimal.valueOf(row.quantity())) == 0) return false;
        double amount = total.doubleValue();
        if (!Double.isFinite(amount)) throw new IllegalArgumentException("规格数量超出范围");
        purchases.updateNormalizedRecordAfterRuleApply(row.id(), rule.normalizedName(), amount, rule.standardUnit(),
                prices.calculate(row.amount(), amount), "include", rule.id());
        boolean remember = command.remember() && identity(row).reusable();
        reviews.resolveImported(row.id(), false, remember ? ImportedProductResolver.CONFIRMED_ALIAS + ":" + rule.id() : "人工确认导入商品");
        return true;
    }

    private BigDecimal quantity(ImportReviewRow row, ProductRule rule, Command command) {
        if (command.singleQuantity() != null) {
            if (command.singleQuantity().signum() <= 0 || row.pieces() == null || row.pieces() <= 0) {
                throw new IllegalArgumentException("明细 " + row.id() + " 需要有效的原始件数和单件含量");
            }
            return InventoryPolicy.convert(command.singleQuantity(), command.unit(), rule.standardUnit(), null)
                    .multiply(BigDecimal.valueOf(row.pieces()));
        }
        if (row.quantity() != null && row.quantity() > 0) {
            try {
                return InventoryPolicy.convert(BigDecimal.valueOf(row.quantity()), row.unit(), rule.standardUnit(), row.sku());
            } catch (IllegalArgumentException ignored) {
                // The previous rule did not agree with the confirmed unit. Re-read the original SKU and count.
            }
        }
        if (row.pieces() == null || row.pieces() <= 0) {
            throw new IllegalArgumentException("明细 " + row.id() + " 缺少可换算规格");
        }
        var spec = specs.parseForImport(row.sku(), row.title(), ProductRuleMatchResult.matched(rule, row.title()));
        if (spec.parsed() && !spec.reviewRequired()) {
            return InventoryPolicy.convert(BigDecimal.valueOf(spec.quantity()), spec.unit(), rule.standardUnit(), null)
                    .multiply(BigDecimal.valueOf(row.pieces()));
        }
        if (!spec.reviewRequired()) {
            var counted = quantities.parse(rule.normalizedName(), rule.standardUnit(), row.title(), row.sku(),
                    row.amount(), row.pieces(), "件");
            if (!counted.needReview() && counted.quantity() != null) {
                try {
                    return InventoryPolicy.convert(BigDecimal.valueOf(counted.quantity()), counted.unit(), rule.standardUnit(), null);
                } catch (IllegalArgumentException ignored) { }
            }
        }
        throw new IllegalArgumentException("明细 " + row.id() + " 缺少可换算规格，请补充单件含量");
    }

    private ImportedProductResolver.Identity identity(ImportReviewRow row) {
        return ImportedProductResolver.identity(row.owner(), row.platform(), row.sourceIdentityKey());
    }

    private Counts counts(List<ImportReviewRow> rows) {
        long pending = rows.stream().filter(row -> row.pendingReasons() != null).count();
        long confirmed = rows.stream().filter(row -> row.pendingReasons() == null && "include".equals(row.decision())).count();
        return new Counts(rows.size(), confirmed, rows.size() - pending - confirmed, pending);
    }

    public record Command(List<Long> recordIds, String action, String ruleCode, boolean remember,
                          BigDecimal singleQuantity, String unit) { }
    public record Group(List<ImportReviewRow> rows, List<String> candidates, String matchStatus) { }
    public record Counts(long total, long confirmed, long excluded, long pending) { }
    public record Queue(List<Group> groups, Counts counts) { }
    public record Result(int updated, Counts counts, ImportFeedback feedback) { }
}
