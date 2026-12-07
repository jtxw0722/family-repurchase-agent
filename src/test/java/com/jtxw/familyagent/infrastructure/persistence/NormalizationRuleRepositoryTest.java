package com.jtxw.familyagent.infrastructure.persistence;

import com.jtxw.familyagent.application.NormalizationLibraryService;
import com.jtxw.familyagent.common.ClockUtils;
import com.jtxw.familyagent.domain.model.NormalizationLibraryItem;
import com.jtxw.familyagent.domain.model.PriceOverviewItem;
import com.jtxw.familyagent.domain.policy.PriceDecisionPolicy;
import com.jtxw.familyagent.domain.policy.PriceDecisionThresholds;
import com.jtxw.familyagent.domain.policy.ProductRule;
import com.jtxw.familyagent.domain.policy.ProductRuleMatcher;
import com.jtxw.familyagent.domain.policy.UnitFamily;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * @Author: jtxw
 * @Date: 2026/11/19 19:39:30
 * @Description: 归一化规则仓储测试，验证 SQLite 规则加载、有效样本及首页价格摘要的统计口径
 */
class NormalizationRuleRepositoryTest {
    /**
     * 测试用数据库访问模板，每个测试使用独立 SQLite 文件。
     */
    private JdbcTemplate jdbcTemplate;
    /**
     * 被测归一化规则仓储。
     */
    private NormalizationRuleRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        Path dir = Path.of("target", "normalization-rule-repository-test");
        Files.createDirectories(dir);
        Path db = dir.resolve("normalization-rules.sqlite");
        Files.deleteIfExists(db);
        Files.deleteIfExists(Path.of(db + "-shm"));
        Files.deleteIfExists(Path.of(db + "-wal"));

        DataSource dataSource = new DriverManagerDataSource("jdbc:sqlite:" + db);
        jdbcTemplate = new JdbcTemplate(dataSource);
        new DatabaseInitializer(jdbcTemplate).initialize();
        repository = new NormalizationRuleRepository(jdbcTemplate);
    }

    @Test
    void shouldMigrateExistingRulesAndPersistOrderForLibraryAndPriceOverview() {
        jdbcTemplate.execute("ALTER TABLE normalization_rules DROP COLUMN display_order");
        jdbcTemplate.update("UPDATE normalization_rules SET priority = 110 WHERE rule_code = 'laundry_detergent'");
        DatabaseInitializer initializer = new DatabaseInitializer(jdbcTemplate);
        initializer.initialize();
        List<String> original = repository.listRuleCodesInDisplayOrder();
        assertThat(original).containsExactly("laundry_detergent", "cat_litter", "cat_food", "tissue");

        var service = new NormalizationLibraryService(initializer, repository);
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(jdbcTemplate.getDataSource()));
        List<String> desired = List.of("tissue", "cat_food", "laundry_detergent", "cat_litter");
        assertThat(transaction.<List<NormalizationLibraryItem>>execute(status -> service.saveDisplayOrder(original, desired)))
                .extracting(NormalizationLibraryItem::ruleCode).containsExactlyElementsOf(desired);
        assertThat(transaction.<List<NormalizationLibraryItem>>execute(status -> service.saveDisplayOrder(original, desired)))
                .extracting(NormalizationLibraryItem::ruleCode).containsExactlyElementsOf(desired);
        assertThatThrownBy(() -> transaction.execute(status ->
                service.saveDisplayOrder(original, List.of("cat_food", "tissue", "cat_litter", "laundry_detergent"))))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> transaction.execute(status ->
                service.saveDisplayOrder(original, List.of("tissue", "tissue", "cat_food", "cat_litter"))))
                .isInstanceOf(IllegalArgumentException.class);

        initializer.initialize();
        var reopenedRepository = new NormalizationRuleRepository(new JdbcTemplate(jdbcTemplate.getDataSource()));
        assertThat(reopenedRepository.listPriceOverview()).extracting(PriceOverviewItem::normalizedName)
                .containsExactly("纸巾", "猫粮", "洗衣液", "猫砂");
        reopenedRepository.createRule("freeze_drying", "冻干", "宠物用品", "g", "weight", 150, "manual");
        assertThat(reopenedRepository.listRuleCodesInDisplayOrder())
                .containsExactly("tissue", "cat_food", "laundry_detergent", "cat_litter", "freeze_drying");
        assertThat(reopenedRepository.listEnabledProductRules()).extracting(ProductRule::id)
                .containsExactly("freeze_drying", "laundry_detergent", "cat_litter", "cat_food", "tissue");
    }

    @Test
    void shouldLoadEnabledRulesFromSqliteWithKeywordsAndUnits() {
        List<ProductRule> rules = repository.listEnabledProductRules();

        ProductRule catLitter = rules.stream()
                .filter(rule -> "cat_litter".equals(rule.id()))
                .findFirst()
                .orElseThrow();
        assertThat(catLitter.normalizedName()).isEqualTo("猫砂");
        assertThat(catLitter.category()).isEqualTo("宠物用品");
        assertThat(catLitter.standardUnit()).isEqualTo("kg");
        assertThat(catLitter.unitFamily()).isEqualTo(UnitFamily.WEIGHT);
        assertThat(catLitter.includeKeywords()).contains("猫砂", "豆腐砂", "膨润土");
        assertThat(catLitter.excludeKeywords()).contains("猫砂盆", "猫砂铲");
        assertThat(catLitter.priority()).isEqualTo(100);
    }

    @Test
    void shouldMatchIncludeAndExcludeKeywordsThroughSqliteProvider() {
        ProductRuleMatcher matcher = new ProductRuleMatcher(new SqliteProductRuleProvider(repository));

        assertThat(matcher.match("猫砂").normalizedName()).isEqualTo("猫砂");
        assertThat(matcher.match("豆腐砂").normalizedName()).isEqualTo("猫砂");
        assertThat(matcher.match("膨润土").normalizedName()).isEqualTo("猫砂");
        assertThat(matcher.match("猫粮").normalizedName()).isEqualTo("猫粮");
        assertThat(matcher.match("纸巾").normalizedName()).isEqualTo("纸巾");
        assertThat(matcher.match("洗衣液").normalizedName()).isEqualTo("洗衣液");
        assertThat(matcher.match("猫砂盆大号防外溅").matched()).isFalse();
        assertThat(matcher.match("猫砂铲").matched()).isFalse();
        assertThat(matcher.match("猫粮勺").matched()).isFalse();
        assertThat(matcher.match("储粮桶").matched()).isFalse();
        assertThat(matcher.match("纸巾盒").matched()).isFalse();
        assertThat(matcher.match("洗衣液瓶").matched()).isFalse();
    }

    @Test
    void shouldReturnLibraryItemsWithDynamicSampleCount() {
        insertPurchaseRecord(1L, "猫砂", "include", 0, "unique", 6.8D, 68.0D);
        insertPurchaseRecord(2L, "猫砂", "exclude", 0, "unique", 6.9D, 69.0D);
        insertPurchaseRecord(3L, "猫砂", "include", 1, "duplicate", 7.0D, 70.0D);
        insertPurchaseRecord(4L, "猫砂", "include", 0, "unique", null, 71.0D);

        List<NormalizationLibraryItem> items = repository.listLibraryItems();

        NormalizationLibraryItem catLitter = items.stream()
                .filter(item -> "猫砂".equals(item.normalizedName()))
                .findFirst()
                .orElseThrow();
        assertThat(catLitter.ruleCode()).isEqualTo("cat_litter");
        assertThat(catLitter.category()).isEqualTo("宠物用品");
        assertThat(catLitter.standardUnit()).isEqualTo("kg");
        assertThat(catLitter.unitFamily()).isEqualTo("weight");
        assertThat(catLitter.keywords()).contains("猫砂", "豆腐砂");
        assertThat(catLitter.excludeKeywords()).contains("猫砂盆", "猫砂铲");
        assertThat(catLitter.sampleCount()).isEqualTo(1);
        assertThat(catLitter.medianUnitPrice()).isEqualByComparingTo("6.8");
        assertThat(catLitter.enabled()).isTrue();
        assertThat(catLitter.source()).isEqualTo("system");
    }

    @Test
    void shouldReturnNullMedianWhenNoEffectiveSamplesExist() {
        assertThat(catLitterItem().medianUnitPrice()).isNull();
        insertPurchaseRecord(1L, "猫砂", "exclude", 0, "unique", 9D, 90D);
        insertPurchaseRecord(2L, "猫砂", "include", 1, "duplicate", 8D, 80D);
        insertPurchaseRecord(3L, "猫砂", "include", 0, "unique", null, 70D);
        insertPurchaseRecord(4L, "猫砂", "include", 0, "unique", 6D, 0D);
        insertPurchaseRecord(5L, "猫砂", "include", 0, "pending", 5D, 50D);
        assertThat(catLitterItem().medianUnitPrice()).isNull();
    }

    @Test
    void shouldSelectMiddlePriceFromUnsortedOddSamples() {
        insertPurchaseRecord(1L, "猫砂", "include", 0, "unique", 9D, 90D);
        insertPurchaseRecord(2L, "猫砂", "include", 0, "unique", 1D, 10D);
        insertPurchaseRecord(3L, "猫砂", "include", 0, "unique", 5D, 50D);
        assertThat(catLitterItem().medianUnitPrice()).isEqualByComparingTo("5");
    }

    @Test
    void shouldAverageTwoMiddlePricesAndIgnoreInvalidRecordsForEvenSamples() {
        insertPurchaseRecord(1L, "猫砂", "include", 0, "unique", 9.99D, 99.9D);
        insertPurchaseRecord(2L, "猫砂", "include", 0, "unique", 1.11D, 11.1D);
        insertPurchaseRecord(3L, "猫砂", "include", 0, "unique", 2.22D, 22.2D);
        insertPurchaseRecord(4L, "猫砂", "include", 0, "unique", 8.88D, 88.8D);
        insertPurchaseRecord(5L, "猫砂", "exclude", 0, "unique", 100D, 1000D);
        insertPurchaseRecord(6L, "猫砂", "include", 1, "duplicate", 100D, 1000D);
        insertPurchaseRecord(7L, "猫砂", "include", 0, "unique", 100D, 0D);
        insertPurchaseRecord(8L, "猫砂", "include", 0, "pending", 100D, 1000D);
        insertPurchaseRecord(9L, "猫粮", "include", 0, "unique", 100D, 1000D);
        assertThat(catLitterItem().medianUnitPrice()).isEqualByComparingTo("5.55");
    }

    @Test
    void shouldKeepIdenticalPricesAsSeparateEffectiveSamples() {
        insertPurchaseRecord(1L, "猫砂", "include", 0, "unique", 1D, 10D);
        insertPurchaseRecord(2L, "猫砂", "include", 0, "unique", 1D, 10D);
        insertPurchaseRecord(3L, "猫砂", "include", 0, "unique", 10D, 100D);
        insertPurchaseRecord(4L, "猫砂", "include", 0, "unique", 100D, 1000D);
        assertThat(catLitterItem().medianUnitPrice()).isEqualByComparingTo("5.5");
    }

    @Test
    void shouldExcludeOtherUnitsAndIncludeAllHouseholdOwners() {
        insertPurchaseRecord(1L, "猫砂", "include", 0, "unique", 6D, 60D);
        insertPurchaseRecord(2L, "猫砂", "include", 0, "unique", 8D, 80D);
        insertPurchaseRecord(3L, "猫砂", "include", 0, "unique", 100D, 1000D);
        jdbcTemplate.update("UPDATE purchase_records SET unit = 'g' WHERE id = 3");
        jdbcTemplate.update("UPDATE purchase_records SET owner = 'owner_a' WHERE id = 1");
        jdbcTemplate.update("UPDATE purchase_records SET owner = 'owner_b', unit = ' KG ' WHERE id = 2");
        assertThat(catLitterItem().medianUnitPrice()).isEqualByComparingTo("7");
        jdbcTemplate.update("UPDATE purchase_records SET unit = 'g'");
        assertThat(catLitterItem().medianUnitPrice()).isNull();
    }

    @Test
    void shouldPreserveDecimalPrecisionWhenAveraging() {
        insertPurchaseRecord(1L, "猫砂", "include", 0, "unique", 1.001D, 10.01D);
        insertPurchaseRecord(2L, "猫砂", "include", 0, "unique", 1.002D, 10.02D);
        assertThat(catLitterItem().medianUnitPrice()).isEqualByComparingTo("1.0015");
    }

    /**
     * 验证首页批量聚合使用同单位人民币样本，且最近购买以日期和记录主键确定。
     */
    @Test
    void shouldSummarizeComparablePricesAndRetainRulesWithoutSamples() {
        insertPurchaseRecord(1L, "猫砂", "include", 0, "unique", 3.1D, 31D);
        insertPurchaseRecord(2L, "猫砂", "include", 0, "unique", 5.5D, 55D);
        insertPurchaseRecord(3L, "猫砂", "include", 0, "unique", 8.88D, 88.8D);
        insertPurchaseRecord(4L, "猫砂", "include", 0, "unique", 9.99D, 99.9D);
        insertPurchaseRecord(5L, "猫砂", "include", 0, "unique", 0.1D, 1D);
        insertPurchaseRecord(6L, "猫砂", "include", 0, "unique", 0.1D, 1D);
        insertPurchaseRecord(7L, "猫砂", "include", 1, "duplicate", 0.1D, 1D);
        jdbcTemplate.update("UPDATE purchase_records SET order_time = '2026-11-16 12:00:00' WHERE id IN (2, 3)");
        jdbcTemplate.update("UPDATE purchase_records SET order_time = '2026-11-18', unit = 'g' WHERE id = 5");
        jdbcTemplate.update("UPDATE purchase_records SET order_time = '2026-11-18', currency = 'USD' WHERE id = 6");
        jdbcTemplate.update("UPDATE purchase_records SET order_time = '2026-11-18' WHERE id = 7");
        jdbcTemplate.update("UPDATE purchase_records SET unit = ' KG ' WHERE id = 3");

        List<PriceOverviewItem> rows = repository.listPriceOverview();
        var history = new PurchaseRecordRepository(jdbcTemplate).listPriceHistoryRecords("猫砂");
        var baseline = new PriceDecisionPolicy(new PriceDecisionThresholds(0.9D, 1.1D))
                .baseline("猫砂", "猫砂", "kg", history);
        assertThat(rows).filteredOn(row -> "猫砂".equals(row.normalizedName())).singleElement().satisfies(row -> {
            assertThat(row.category()).isEqualTo("宠物用品");
            assertThat(row.historicalMin()).isEqualByComparingTo("3.1");
            assertThat(row.historicalMedian()).isEqualByComparingTo("7.19");
            assertThat(row.latestUnitPrice()).isEqualByComparingTo("8.88");
            assertThat(row.latestPurchaseDate()).isEqualTo("2026-11-16");
            assertThat(row.sampleCount()).isEqualTo(4).isEqualTo(baseline.sampleSize());
            assertThat(row.historicalMin().doubleValue()).isEqualTo(baseline.historicalMin());
            assertThat(row.historicalMedian().doubleValue()).isEqualTo(baseline.historicalMedian());
        });
        assertThat(rows).filteredOn(row -> "猫粮".equals(row.normalizedName())).singleElement().satisfies(row -> {
            assertThat(row.historicalMin()).isNull();
            assertThat(row.latestUnitPrice()).isNull();
            assertThat(row.sampleCount()).isZero();
        });
    }

    /** 读取猫砂规则，复用真实 SQLite 查询路径验证列表展示值。 */
    private NormalizationLibraryItem catLitterItem() {
        return repository.listLibraryItems().stream()
                .filter(item -> "cat_litter".equals(item.ruleCode())).findFirst().orElseThrow();
    }

    @Test
    void shouldSyncKeywordsByMatchTypeSnapshot() {
        NormalizationRuleRepository.NormalizationRuleRow catFood = repository.findRuleByCode("cat_food")
                .orElseThrow();

        repository.syncKeywords(catFood.id(), "exclude", List.of("猫粮勺", "冻干"), 90, "manual");

        NormalizationLibraryItem updatedItem = repository.listLibraryItems().stream()
                .filter(item -> "cat_food".equals(item.ruleCode()))
                .findFirst()
                .orElseThrow();
        assertThat(updatedItem.excludeKeywords()).containsExactly("猫粮勺", "冻干");
        assertThat(updatedItem.keywords()).contains("猫粮", "幼猫粮");

        List<NormalizationRuleRepository.NormalizationRuleKeywordRow> excludeRows =
                repository.listKeywords(catFood.id(), "exclude");
        assertThat(excludeRows).anyMatch(keyword -> "储粮桶".equals(keyword.keyword()) && !keyword.enabled());
        assertThat(excludeRows).anyMatch(keyword -> "冻干".equals(keyword.keyword()) && keyword.enabled());

        repository.syncKeywords(catFood.id(), "exclude", List.of("猫粮勺", "储粮桶"), 90, "manual");

        NormalizationLibraryItem restoredItem = repository.listLibraryItems().stream()
                .filter(item -> "cat_food".equals(item.ruleCode()))
                .findFirst()
                .orElseThrow();
        assertThat(restoredItem.excludeKeywords()).containsExactly("猫粮勺", "储粮桶");
        assertThat(restoredItem.excludeKeywords()).doesNotContain("冻干");
        assertThat(repository.listKeywords(catFood.id(), "exclude"))
                .anyMatch(keyword -> "储粮桶".equals(keyword.keyword()) && keyword.enabled());
    }

    /**
     * 插入购买记录样本，用于验证名称库 sampleCount 与价格基准线有效样本口径一致。
     *
     * @param id             购买记录 ID
     * @param normalizedName 归一化商品名称
     * @param decision       统计决策
     * @param duplicate      是否重复，1 表示重复
     * @param dedupeStatus   去重状态
     * @param unitPrice      单价，允许为空
     * @param totalAmount    统计金额，单位为元
     */
    private void insertPurchaseRecord(long id,
                                      String normalizedName,
                                      String decision,
                                      int duplicate,
                                      String dedupeStatus,
                                      Double unitPrice,
                                      Double totalAmount) {
        jdbcTemplate.update("""
                INSERT INTO purchase_records(id, product_name, normalized_name, quantity, unit, total_amount,
                    unit_price, decision, is_duplicate, dedupe_status, created_at)
                VALUES (?, ?, ?, 10, 'kg', ?, ?, ?, ?, ?, ?)
                """, id, normalizedName, normalizedName, totalAmount, unitPrice, decision, duplicate,
                dedupeStatus, ClockUtils.nowText());
    }
}
