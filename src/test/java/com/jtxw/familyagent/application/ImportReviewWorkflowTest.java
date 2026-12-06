package com.jtxw.familyagent.application;

import com.jtxw.familyagent.common.ClockUtils;
import com.jtxw.familyagent.domain.model.ImportFeedback.State;
import com.jtxw.familyagent.domain.model.OnlineImportRow;
import com.jtxw.familyagent.infrastructure.importer.OnlineOrderFileReader;
import com.jtxw.familyagent.infrastructure.persistence.InventoryRepository;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.*;

/**
 * @Author: jtxw
 * @Date: 2026/12/06 16:40:25
 * @Description: 验证导入审核、商品匹配、撤销排除和库存预测联动
 */
@SpringBootTest(properties = {
        "spring.config.import=optional:classpath:order-import-p1-no-env.properties",
        "family-agent.normalization.llm.enabled=false",
        "family-agent.inventory.low-sample-threshold=1",
        "family-agent.parse-order-image.model.enabled=false",
        "family-agent.parse-order-image.local-ocr.enabled=false"
})
class ImportReviewWorkflowTest {
    private static final String DATABASE = "jdbc:sqlite:./target/order-import-p1-" + UUID.randomUUID() + ".sqlite";
    private static final String HEADER = "订单号,订单提交时间,订单状态,店铺名称,商品名称,商品链接,型号款式,商品数量,商品金额,实付金额,运费\n";
    @Autowired OnlineOrderImportService online;
    @Autowired ImportApplicationService files;
    @Autowired ImportReviewService review;
    @Autowired ReviewApplicationService riskReview;
    @Autowired InventoryRepository inventory;
    @Autowired InventoryApplicationService inventoryApp;
    @Autowired InventoryTimelineService timeline;
    @Autowired OnlineOrderFileReader reader;
    @Autowired JdbcTemplate jdbc;
    @TempDir Path temp;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DATABASE);
    }

    @BeforeEach
    void clear() {
        for (String table : List.of("inventory_receipts", "inventory_purchase_links", "inventory_consumption_rates",
                "inventory_requests", "replenishment_predictions", "replenishment_settings", "inventory_items",
                "order_import_sources", "order_import_amounts", "order_import_files", "review_items",
                "purchase_records", "raw_import_batches")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    @Test
    void persistsFailedAndUnknownRowsOnBothPathsAndPreservesTheirSource() throws Exception {
        String csv = HEADER + row("TEST-100", "琥珀材料", "4.5kg", "1", "2026-10-01")
                + row("TEST-200", "已损坏明细", "2kg", "invalid", "2026-10-02")
                + row("TEST-300", "电影票", "暂无", "1", "2026-10-03");
        var preview = preview(csv, "web");
        assertThat(preview).extracting(OnlineImportRow::normalizationStatus)
                .containsExactly("UNKNOWN", "PARSE_FAILED", "EXCLUDED");
        assertThat(preview).allMatch(OnlineImportRow::reviewIntake);
        assertThat(online.commit(preview.stream().map(this::select).toList()).savedRows()).hasSize(3);
        files.importFile(Files.writeString(temp.resolve("p1.csv"), csv), "file");
        assertThat(count("SELECT count(*) FROM purchase_records")).isEqualTo(6);
        assertThat(count("SELECT count(*) FROM purchase_records WHERE decision='include'")).isZero();
        var queue = review.queue(false);
        assertThat(queue.counts().pending()).isEqualTo(4);
        assertThat(queue.groups().stream().flatMap(g -> g.rows().stream()).toList()).allSatisfy(row -> {
            assertThat(row.sourceRow()).isIn(2, 3);
            assertThat(row.sourceBatch()).isNotBlank();
            if ("file".equals(row.owner())) assertThat(row.batchId()).isPositive();
        });
        assertThat(queue.groups().stream().flatMap(g -> g.rows().stream())
                .map(row -> row.pendingReasons()).toList()).anyMatch(reason -> reason.contains("ORDER_IMPORT_PARSE_ERROR"));
        assertThat(online.commit(preview.stream().map(this::select).toList()).duplicateRows()).hasSize(3);
    }

    @Test
    void catalogMatchesAndDistinctMaterialsRemainCandidatesUntilConfirmed() throws Exception {
        String csv = HEADER + row("TEST-100", "猫砂", "4kg", "1", "2026-10-01")
                + row("TEST-200", "某品牌豆腐猫砂", "4kg", "1", "2026-10-02")
                + row("TEST-300", "某品牌膨润土猫砂", "5kg", "1", "2026-10-03")
                + row("TEST-400", "甲品牌猫粮", "5kg", "1", "2026-10-05")
                + row("TEST-500", "乙品牌猫粮", "5kg", "1", "2026-10-06")
                + row("TEST-600", "猫砂", "矿砂 5kg", "1", "2026-10-07");
        var p = preview(csv, "web");
        assertThat(p).extracting(OnlineImportRow::normalizationStatus)
                .containsOnly("CANDIDATE");
        online.commit(p.stream().map(this::select).toList());
        files.importFile(Files.writeString(temp.resolve("materials.csv"), csv), "file");
        var decision = jdbc.queryForList("SELECT decision FROM purchase_records ORDER BY id", String.class);
        assertThat(decision).hasSize(12).containsOnly("exclude");
        assertThat(review.queue(false).groups()).hasSize(12);
    }

    @Test
    void reviewsSameIdentityInPlaceAndReusesConfirmationOnlyWithinScope() throws Exception {
        String csv = HEADER + row("TEST-100", "琥珀材料", "4.5kg", "1", "2026-10-01")
                + row("TEST-200", "琥珀材料", "4.5kg", "2", "2026-10-03")
                + row("TEST-300", "贝壳材料", "4.5kg", "1", "2026-10-04");
        files.importFile(Files.writeString(temp.resolve("review.csv"), csv), "home");
        var queue = review.queue(false);
        var group = queue.groups().stream().filter(g -> g.rows().size() == 2).findFirst().orElseThrow();
        List<Long> ids = group.rows().stream().map(row -> row.id()).toList();
        var another = queue.groups().stream().filter(g -> g.rows().size() == 1).findFirst().orElseThrow().rows().get(0);
        assertThatThrownBy(() -> review.apply(confirm(List.of(ids.get(0), another.id()))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(review.queue(false).counts().pending()).isEqualTo(3);
        long second = ids.stream().min(Long::compare).orElseThrow();
        jdbc.execute("CREATE TRIGGER p1_review_failure BEFORE UPDATE ON purchase_records WHEN OLD.id=" + second
                + " BEGIN SELECT RAISE(ABORT,'audit fault'); END");
        try {
            assertThatThrownBy(() -> review.apply(confirm(ids))).isInstanceOf(org.springframework.dao.DataAccessException.class);
        } finally {
            jdbc.execute("DROP TRIGGER p1_review_failure");
        }
        assertThat(review.queue(false).counts().pending()).isEqualTo(3);
        assertThat(review.apply(confirm(ids)).updated()).isEqualTo(2);
        assertThat(review.apply(confirm(ids)).updated()).isZero();
        assertThat(count("SELECT count(*) FROM purchase_records")).isEqualTo(3);
        assertThat(jdbc.queryForList("SELECT quantity FROM purchase_records WHERE decision='include' ORDER BY id", Double.class))
                .containsExactly(4.5, 9.0);
        assertThat(review.apply(new ImportReviewService.Command(List.of(another.id()), "exclude", null, false, null, null))
                .counts().excluded()).isEqualTo(1);

        String later = HEADER + row("TEST-400", "琥珀材料", "4.5kg", "1", "2026-10-07");
        assertThat(preview(later, "home").get(0).normalizationStatus()).isEqualTo("ALIAS");
        assertThat(preview(later, "other").get(0).normalizationStatus()).isEqualTo("UNKNOWN");
        files.importFile(Files.writeString(temp.resolve("later.csv"), later), "home");
        assertThat(count("SELECT count(*) FROM purchase_records WHERE decision='include'")).isEqualTo(3);
    }

    @Test
    void isolatesDifferentListingsAndSkuIdsAcrossBothImportPaths() throws Exception {
        String a = "https://item.taobao.com/item.htm?id=101";
        String b = "https://item.taobao.com/item.htm?id=202";
        String missing = "https://item.taobao.com/item.htm";
        String header = HEADER.stripTrailing() + ",SKU ID\n";
        String first = header
                + listingRow("ORDER-101", "猫砂", "4.5kg", "1", "2026-10-01", a).stripTrailing() + ",11\n"
                + listingRow("ORDER-102", "猫砂", "4.5kg", "1", "2026-10-01", b).stripTrailing() + ",11\n"
                + listingRow("ORDER-103", "猫砂", "4.5kg", "1", "2026-10-02", a).stripTrailing() + ",12\n"
                + listingRow("ORDER-104", "猫砂", "4.5kg", "1", "2026-10-03", missing).stripTrailing() + ",11\n"
                + listingRow("ORDER-105", "猫砂", "4.5kg", "1", "2026-10-04", missing).stripTrailing() + ",11\n";
        Path firstFile = Files.writeString(temp.resolve("identities.csv"), first);
        assertThat(preview(first, "home")).noneMatch(OnlineImportRow::selected);
        assertThat(files.importFile(firstFile, "home").getFeedback().getAutomaticallyNormalized()).isZero();
        var groups = review.queue(false).groups();
        assertThat(groups).hasSize(5).allSatisfy(group -> assertThat(group.rows()).hasSize(1));
        var ids = groups.stream().map(g -> g.rows().get(0))
                .collect(Collectors.toMap(r -> r.sourceRow(), r -> r.id()));
        for (var conflict : List.of(List.of(2, 3), List.of(2, 4), List.of(5, 6))) {
            var forgedIds = conflict.stream().map(ids::get).toList();
            assertThatThrownBy(() -> review.apply(confirm(forgedIds))).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(review.queue(false).counts().pending()).isEqualTo(5);
        review.apply(confirm(List.of(ids.get(2))));
        var second = header
                + listingRow("ORDER-201", "某品牌猫砂新标题", "4.5kg", "2", "2026-11-01", a).stripTrailing() + ",11\n"
                + listingRow("ORDER-202", "猫砂", "4.5kg", "1", "2026-11-01", b).stripTrailing() + ",11\n"
                + listingRow("ORDER-203", "猫砂", "4.5kg", "1", "2026-11-02", a).stripTrailing() + ",12\n"
                + listingRow("ORDER-204", "猫砂", "4.5kg", "1", "2026-11-03", missing).stripTrailing() + ",11\n";
        var rows = preview(second, "home");
        assertThat(rows).extracting(OnlineImportRow::normalizationStatus)
                .containsExactly("ALIAS", "CANDIDATE", "CANDIDATE", "CANDIDATE");
        assertThat(rows.get(0).quantity()).isEqualTo(9D);
        assertThat(online.commit(rows.stream().map(this::select).toList()).feedback().getAutomaticallyNormalized()).isEqualTo(1);
        assertThat(online.commit(rows.stream().map(this::select).toList()).duplicateRows()).hasSize(4);
        assertThat(files.importFile(firstFile, "home").importedCount()).isZero();
        review.apply(confirm(List.of(ids.get(3))));
        assertThat(preview(second, "home").stream().limit(2)).extracting(OnlineImportRow::normalizationStatus)
                .containsExactly("ALIAS", "ALIAS");
        assertThat(jdbc.queryForList("SELECT s.source_identity_key FROM order_import_sources s JOIN purchase_records p "
                + "ON p.id=s.purchase_id WHERE p.id IN (?, ?) AND p.normalization_rule='cat_litter'", String.class, ids.get(2), ids.get(3)))
                .containsExactlyInAnyOrder("101:sku:11", "202:sku:11");
    }

    @Test
    void bothExcelReadersPreserveReliableIdCellsAndRejectRoundedSkuNumbers() throws Exception {
        byte[] input;
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook();
             var bytes = new java.io.ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            var header = sheet.createRow(0);
            String[] names = (HEADER.stripTrailing() + ",,淘宝商品ID,SKU ID").split(",");
            for (int col = 0; col < names.length; col++) header.createCell(col).setCellValue(names[col]);
            for (int index = 1; index <= 2; index++) {
                var line = sheet.createRow(index);
                String[] values = listingRow("SHEET-" + index, "测试猫砂", "4.5kg", "1", "2026-10-0" + index,
                        "https://detail.tmall.hk/item.htm").stripTrailing().split(",");
                for (int col = 0; col < values.length; col++) line.createCell(col).setCellValue(values[col]);
                line.createCell(12).setCellValue(9876543210D);
                if (index == 1) line.createCell(13).setCellValue("123456789012345678");
                else line.createCell(13).setCellValue(123456789012345678D);
            }
            workbook.write(bytes);
            input = bytes.toByteArray();
        }
        var onlineRows = online.preview(Base64.getEncoder().encodeToString(input), "xlsx", "web").rows();
        online.commit(onlineRows.stream().map(this::select).toList());
        files.importFile(Files.write(temp.resolve("ids.xlsx"), input), "file");
        for (String owner : List.of("web", "file")) {
            assertThat(jdbc.queryForList("""
                    SELECT s.source_identity_key FROM order_import_sources s JOIN purchase_records p ON p.id=s.purchase_id
                    WHERE p.owner=? ORDER BY s.source_row
                    """, String.class, owner)).containsExactly("9876543210:sku:123456789012345678", null);
        }
    }

    @Test
    void retainsLegacyAliasAsCandidateAndDoesNotInheritListingFromMainLine() throws Exception {
        String first = HEADER + row("ALIAS-1", "青色补充装", "500ml", "1", "2026-10-01");
        files.importFile(Files.writeString(temp.resolve("legacy-first.csv"), first), "home");
        long id = review.queue(false).groups().get(0).rows().get(0).id();
        review.apply(new ImportReviewService.Command(List.of(id), "confirm", "laundry_detergent", true, null, null));
        jdbc.update("UPDATE review_items SET review_note='import_confirmed_identity_v1:laundry_detergent' WHERE record_id=?", id);
        jdbc.update("UPDATE order_import_sources SET source_identity_key=NULL WHERE purchase_id=?", id);

        String main = row("ALIAS-2", "青色补充装", "500ml", "1", "2026-11-01");
        String later = HEADER + main + ",,,,青色补充装,,500ml,1,20,,\n";
        var rows = preview(later, "home");
        assertThat(rows).extracting(OnlineImportRow::normalizationStatus).containsOnly("CANDIDATE");
        assertThat(rows.get(1).candidates()).contains("洗衣液");
        files.importFile(Files.writeString(temp.resolve("legacy-second.csv"), later), "home");
        assertThat(jdbc.queryForObject("SELECT source_identity_key FROM order_import_sources WHERE source_row=3", String.class)).isNull();
        assertThat(review.queue(false).groups()).hasSize(2);
        assertThat(count("SELECT count(*) FROM purchase_records WHERE decision='include'")).isEqualTo(1);
    }

    @Test
    void confirmedAliasUsesTargetUnitFamilyForLaterImports() throws Exception {
        String first = HEADER + row("ALIAS-1", "青色补充装", "500ml", "1", "2026-10-01");
        files.importFile(Files.writeString(temp.resolve("alias-first.csv"), first), "home");
        long id = review.queue(false).groups().get(0).rows().get(0).id();
        review.apply(new ImportReviewService.Command(List.of(id), "confirm", "laundry_detergent", true, null, null));

        String next = HEADER + row("ALIAS-2", "青色补充装", "500ml", "2", "2026-10-14");
        var row = preview(next, "home").get(0);
        assertThat(row.normalizationStatus()).isEqualTo("ALIAS");
        assertThat(row.quantity()).isEqualTo(1D);
        assertThat(row.unit()).isEqualTo("L");
        assertThat(files.importFile(Files.writeString(temp.resolve("alias-next.csv"), next), "home")
                .getFeedback().getAutomaticallyNormalized()).isEqualTo(1);
    }

    @Test
    void fileImportRefreshesEachTrackedProductOnceAndPreservesStockAndManualSettings() throws Exception {
        for (String sku : List.of("9斤", "2kg", "9kg", "3kg")) seedAlias("file", "猫砂", sku, "cat_litter");
        seedAlias("file", "猫粮", "1kg", "cat_food");
        seedAlias("file", "洗衣液", "2L", "laundry_detergent");
        long litter = track("cat_litter", "g");
        long food = track("cat_food", "g");
        inventoryApp.execute(litter, "settings", new InventoryCommand("p1-manual", null, null, null,
                "MANUAL", new BigDecimal("4.5"), "kg", new BigDecimal("14"), 3, null));
        inventoryApp.execute(litter, "snooze", new InventoryCommand("p1-snooze", null, null, null,
                null, null, null, null, null, 7));
        var stockBefore = inventory.find(litter);
        String csv = HEADER + row("FIRST-1", "猫砂", "9斤", "1", "2026-10-01")
                + row("FIRST-2", "猫砂", "2kg", "1", "2026-10-01")
                + row("SECOND", "猫砂", "9kg", "1", "2026-10-15")
                + row("THIRD", "猫砂", "3kg", "1", "2026-10-29")
                + row("FOOD-1", "猫粮", "1kg", "1", "2026-10-15")
                + row("LIQUID-1", "洗衣液", "2L", "1", "2026-10-15")
                + row("GIFT-1", "电影票", "暂无", "1", "2026-10-01");
        Path input = Files.writeString(temp.resolve("estimates.csv"), csv);
        beginCountingRefreshes();
        try {
            var result = files.importFile(input, "file").getFeedback();
            assertThat(result.getAutomaticallyNormalized()).isEqualTo(6);
            assertThat(result.getExcluded()).isEqualTo(1);
            var outcomes = result.getEstimates().stream().collect(Collectors.toMap(e -> e.normalizedName(), Function.identity()));
            assertThat(outcomes.get("猫砂").state()).isEqualTo(State.READY);
            assertThat(outcomes.get("猫砂").sampleCount()).isEqualTo(2);
            assertThat(outcomes.get("猫粮").state()).isEqualTo(State.INSUFFICIENT);
            assertThat(outcomes.get("洗衣液").state()).isEqualTo(State.UNTRACKED);
            assertThat(outcomes.get("猫砂").reminderDate()).isEqualTo(LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(28));
            assertThat(new BigDecimal(inventory.find(litter).get("auto_daily_rate").toString()))
                    .isCloseTo(new BigDecimal("553.57142857"), within(new BigDecimal("0.000001")));
            assertThat(inventory.find(food).get("auto_daily_rate")).isNull();
            assertThat(count("SELECT count(*) FROM p1_refresh_audit")).isEqualTo(2);
            assertThat(count("SELECT count(DISTINCT id) FROM p1_refresh_audit")).isEqualTo(2);
            assertThat(files.importFile(input, "file").getFeedback().getDuplicate()).isEqualTo(7);
            assertThat(count("SELECT count(*) FROM p1_refresh_audit")).isEqualTo(2);
            assertThat(inventory.find(litter)).containsAllEntriesOf(stockBefore.entrySet().stream()
                    .filter(e -> Set.of("current_quantity", "anchor_quantity", "anchor_at", "quantity_recorded_at",
                            "effective_source", "manual_reference_quantity", "manual_reference_unit", "manual_reference_days",
                            "manual_daily_rate", "snoozed_until").contains(e.getKey()))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
            assertThat(count("SELECT count(*) FROM inventory_items")).isEqualTo(2);
            assertThat(count("SELECT count(*) FROM inventory_purchase_links")).isZero();
            assertThat(count("SELECT count(*) FROM inventory_receipts")).isZero();
        } finally {
            endCountingRefreshes();
        }
    }

    @Test
    void onlineImportAndReviewRefreshAfterCommitAndFlagOneInterval() throws Exception {
        seedAlias("web", "猫砂", "9斤", "cat_litter");
        long litter = track("cat_litter", "g");
        String csv = HEADER + row("AUTO-1", "猫砂", "9斤", "1", "2026-10-01")
                + row("REVIEW-1", "琥珀材料", "9kg", "1", "2026-10-15")
                + row("REVIEW-2", "琥珀材料", "9kg", "1", "2026-10-29");
        beginCountingRefreshes();
        try {
            var rows = preview(csv, "web").stream().map(this::select).toList();
            assertThat(online.commit(rows).feedback().getEstimates()).singleElement()
                    .satisfies(estimate -> assertThat(estimate.state()).isEqualTo(State.INSUFFICIENT));
            var group = review.queue(false).groups().get(0);
            long first = group.rows().stream().min(Comparator.comparing(row -> row.purchaseDate())).orElseThrow().id();
            long excluded = group.rows().stream().mapToLong(row -> row.id()).filter(id -> id != first).findFirst().orElseThrow();
            review.apply(new ImportReviewService.Command(List.of(excluded), "exclude", null, false, null, null));
            var feedback = review.apply(confirm(List.of(first))).feedback();
            assertThat(feedback.getEstimates()).singleElement().satisfies(estimate -> {
                assertThat(estimate.state()).isEqualTo(State.READY);
                assertThat(estimate.sampleLabel()).isEqualTo("少样本");
                assertThat(estimate.sampleCount()).isEqualTo(1);
                assertThat(estimate.reminderDate()).isEqualTo(LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(28));
            });
            assertThat(inventory.find(litter)).containsEntry("current_quantity", "10000").containsEntry("purchase_record_count", 2);
            assertThat(online.commit(rows).feedback().getEstimates()).isEmpty();
            assertThat(review.apply(confirm(List.of(first))).feedback().getEstimates()).isEmpty();
            assertThat(count("SELECT count(*) FROM p1_refresh_audit")).isEqualTo(2);
        } finally {
            endCountingRefreshes();
        }
    }

    @Test
    void predictionFailureLeavesPurchasesCommittedAndOtherProductsRefreshed() {
        seedAlias("web", "猫砂", "4.5kg", "cat_litter");
        seedAlias("web", "猫粮", "1kg", "cat_food");
        long litter = track("cat_litter", "g");
        track("cat_food", "g");
        jdbc.execute("CREATE TRIGGER p1_prediction_failure BEFORE INSERT ON replenishment_predictions "
                + "WHEN NEW.inventory_item_id=" + litter + " BEGIN SELECT RAISE(ABORT,'audit fault'); END");
        try {
            String csv = HEADER + row("FAULT-1", "猫砂", "4.5kg", "1", "2026-10-01")
                    + row("FAULT-2", "猫粮", "1kg", "1", "2026-10-01");
            var result = online.commit(preview(csv, "web").stream().map(this::select).toList());
            assertThat(result.savedRows()).hasSize(2);
            assertThat(result.feedback().getEstimates()).extracting(estimate -> estimate.state())
                    .containsExactlyInAnyOrder(State.FAILED, State.INSUFFICIENT);
            assertThat(count("SELECT count(*) FROM purchase_records WHERE decision='include' AND order_time IS NOT NULL")).isEqualTo(2);
            assertThat(count("SELECT count(*) FROM replenishment_predictions")).isEqualTo(1);
        } finally {
            jdbc.execute("DROP TRIGGER p1_prediction_failure");
        }
    }

    @Test
    void excludesClearApparelButReviewsPaymentStagesAndProtectsHouseholdItems() throws Exception {
        String csv = HEADER + row("CAT-1", "男士短袖T恤付尾款", "XL", "1", "2026-10-01")
                + row("CAT-2", "秋冬羽绒服", "M", "1", "2026-10-02")
                + row("CAT-3", "洗衣液付尾款", "2L", "1", "2026-10-03")
                + row("CAT-4", "羽绒服清洗剂", "500ml", "1", "2026-10-04")
                + row("CAT-5", "防滑毛衣衣架", "3件", "1", "2026-10-05")
                + row("CAT-6", "床上用品四件套衬衫款", "1套", "1", "2026-10-06")
                + row("CAT-7", "运动鞋", "42", "1", "2026-10-07")
                + row("CAT-8", "帆布托特包连衣裙搭配", "中号", "1", "2026-10-08")
                + row("CAT-9", "猫砂定金", "4.5kg", "1", "2026-10-09")
                + row("CAT-10", "家用加厚马甲袋", "50只", "1", "2026-10-10");
        var rows = preview(csv, "web");
        assertThat(rows.stream().filter(r -> "EXCLUDED".equals(r.normalizationStatus())).map(OnlineImportRow::rowNumber))
                .containsExactly(2, 3);
        var onlineResult = online.commit(rows.stream().map(this::select).toList()).feedback();
        var fileResult = files.importFile(Files.writeString(temp.resolve("categories.csv"), csv), "file").getFeedback();
        assertThat(onlineResult.getExcluded()).isEqualTo(2);
        assertThat(fileResult.getExcluded()).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM review_items WHERE reason_code='ORDER_PAYMENT_STAGE_REVIEW'")).isEqualTo(4);
        assertThat(jdbc.queryForList("""
                SELECT p.total_amount FROM purchase_records p JOIN review_items v ON v.record_id=p.id
                WHERE v.reason_code='ORDER_PAYMENT_STAGE_REVIEW'
                """, Double.class)).containsOnly(20D);
    }

    @Test
    void reopensManualAndHistoricalAutomaticExclusionsInPlaceAndRefreshesOnlyAfterConfirmation() throws Exception {
        long litter = track("cat_litter", "g");
        inventoryApp.execute(litter, "settings", new InventoryCommand("restore-manual", null, null, null,
                "MANUAL", new BigDecimal("4.5"), "kg", new BigDecimal("14"), 3, null));
        var trackedBefore = inventory.find(litter);
        String csv = HEADER + row("REOPEN-1", "某牌猫砂", "4.5kg", "1", "2026-10-01")
                + row("REOPEN-2", "另一个待确认商品", "4.5kg", "2", "2026-10-15")
                + row("REOPEN-3", "测试家居服", "4.5kg", "1", "2026-10-29");
        var rows = preview(csv, "web").stream().map(this::select).toList();
        var edited = rows.get(2);
        var editedDate = new OnlineImportRow(edited.rowNumber(), edited.productName(), edited.normalizedName(), edited.sku(),
                edited.amount(), edited.quantity(), edited.unit(), edited.platform(), "2026-10-30", edited.owner(), edited.shopName(),
                true, edited.warnings(), edited.importToken());
        online.commit(List.of(rows.get(0), rows.get(1), editedDate));
        var first = reviewRow(2);
        var human = reviewRow(3);
        var auto = reviewRow(4);
        assertThat(auto.exclusionMode()).isEqualTo("automatic");
        assertThat(auto.exclusionReason()).isEqualTo("服饰类商品");
        assertThat(auto.sourcePurchaseDate()).startsWith("2026-10-29");
        assertThat(auto.purchaseDate()).startsWith("2026-10-30");
        assertThat(auto.sourceOrderPaid()).isEqualTo(20D);
        assertThat(auto.sourceProductAmount()).isEqualTo(20D);
        assertThat(auto.pieces()).isEqualTo(1D);
        assertThat(review.queue(false).counts().excluded()).isEqualTo(1);
        review.apply(confirm(List.of(first.id())));
        review.apply(new ImportReviewService.Command(List.of(human.id()), "exclude", null, false, null, null));
        assertThat(reviewRow(3).exclusionMode()).isEqualTo("manual");
        assertThat(inventory.find(litter)).containsEntry("purchase_record_count", 1);
        assertThatThrownBy(() -> review.apply(confirm(List.of(auto.id())))).isInstanceOf(IllegalArgumentException.class);

        jdbc.update("DELETE FROM review_items WHERE record_id=?", auto.id()); // Legacy automatic exclusion stored only on the purchase.
        assertThat(reviewRow(4).exclusionMode()).isEqualTo("automatic");
        var purchaseBefore = jdbc.queryForList("SELECT * FROM purchase_records WHERE id IN (?,?) ORDER BY id", human.id(), auto.id());
        var sourceBefore = jdbc.queryForList("SELECT * FROM order_import_sources WHERE purchase_id IN (?,?) ORDER BY purchase_id", human.id(), auto.id());
        long reviewsBefore = count("SELECT count(*) FROM review_items");
        assertThatThrownBy(() -> review.apply(reopen(List.of(auto.id(), first.id())))).isInstanceOf(IllegalArgumentException.class);
        assertThat(reviewRow(4).pendingReasons()).isNull();
        assertThatThrownBy(() -> review.apply(reopen(List.of(human.id(), 1234567L)))).isInstanceOf(IllegalArgumentException.class);
        long sourceId = human.id();
        jdbc.update("UPDATE order_import_sources SET purchase_id=9876 WHERE purchase_id=?", sourceId);
        try {
            assertThatThrownBy(() -> review.apply(reopen(List.of(human.id())))).isInstanceOf(IllegalArgumentException.class);
        } finally {
            jdbc.update("UPDATE order_import_sources SET purchase_id=? WHERE purchase_id=9876", sourceId);
        }

        var result = review.apply(reopen(List.of(auto.id(), human.id())));
        assertThat(result.updated()).isEqualTo(2);
        assertThat(result.feedback().getEstimates()).isEmpty();
        assertThat(review.apply(reopen(List.of(auto.id(), human.id()))).updated()).isZero();
        assertThat(count("SELECT count(*) FROM review_items")).isEqualTo(reviewsBefore + 1);
        assertThat(reviewRow(4).reopened()).isTrue();
        assertThat(reviewRow(3).reopened()).isTrue();
        assertThat(jdbc.queryForList("SELECT * FROM purchase_records WHERE id IN (?,?) ORDER BY id", human.id(), auto.id()))
                .isEqualTo(purchaseBefore);
        assertThat(jdbc.queryForList("SELECT * FROM order_import_sources WHERE purchase_id IN (?,?) ORDER BY purchase_id", human.id(), auto.id()))
                .isEqualTo(sourceBefore);
        assertThat(inventory.find(litter)).containsEntry("purchase_record_count", 1);
        review.apply(confirm(List.of(human.id())));
        var restored = review.apply(confirm(List.of(auto.id())));
        assertThat(restored.feedback().getEstimates()).singleElement().satisfies(estimate -> {
            assertThat(estimate.state()).isEqualTo(State.READY);
            assertThat(estimate.sampleCount()).isEqualTo(2);
        });
        assertThat(inventory.find(litter)).containsEntry("purchase_record_count", 3)
                .containsAllEntriesOf(trackedBefore.entrySet().stream()
                        .filter(e -> Set.of("current_quantity", "anchor_quantity", "anchor_at", "quantity_recorded_at",
                                "manual_daily_rate", "manual_reference_quantity", "manual_reference_days").contains(e.getKey()))
                        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
    }

    @Test
    void concurrentReopenIsIdempotentAndPaymentRiskStillRequiresReview() throws Exception {
        String csv = HEADER + row("RESTORE-1", "猫砂付尾款", "4.5kg", "1", "2026-10-01");
        files.importFile(Files.writeString(temp.resolve("risk.csv"), csv), "file");
        long id = reviewRow(2).id();
        review.apply(new ImportReviewService.Command(List.of(id), "exclude", null, false, null, null));
        var workers = java.util.concurrent.Executors.newFixedThreadPool(2);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            var tasks = List.of(workers.submit(() -> { start.await(); return review.apply(reopen(List.of(id))).updated(); }),
                    workers.submit(() -> { start.await(); return review.apply(reopen(List.of(id))).updated(); }));
            start.countDown();
            assertThat(List.of(tasks.get(0).get(10, java.util.concurrent.TimeUnit.SECONDS),
                    tasks.get(1).get(10, java.util.concurrent.TimeUnit.SECONDS))).containsExactlyInAnyOrder(0, 1);
        } finally {
            workers.shutdownNow();
        }
        assertThat(count("SELECT count(*) FROM purchase_records")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM review_items")).isEqualTo(2);
        assertThatThrownBy(() -> review.apply(confirm(List.of(id)))).isInstanceOf(IllegalArgumentException.class);
        long riskId = jdbc.queryForObject("SELECT id FROM review_items WHERE reason_code='ORDER_PAYMENT_STAGE_REVIEW'", Long.class);
        riskReview.apply(riskId, "include", "已确认完整实物购买和统计金额");
        assertThat(reviewRow(2).decision()).isEqualTo("exclude");
        assertThat(reviewRow(2).reopened()).isTrue();
        assertThat(review.apply(confirm(List.of(id))).updated()).isEqualTo(1);
        assertThat(reviewRow(2).decision()).isEqualTo("include");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FAMILY_AGENT_TEST_REAL_ORDER_XLSX", matches = ".+")
    void originalWorkbookPersistsEverySuccessfulDetailAndRefreshesTrackedProducts() throws Exception {
        Path original = Path.of(System.getenv("FAMILY_AGENT_TEST_REAL_ORDER_XLSX"));
        byte[] input = Files.readAllBytes(original);
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(input))) {
            var sheet = workbook.getSheetAt(0);
            var rows = reader.read(input, "xlsx");
            long groups = rows.stream().filter(row -> !row.getOrDefault("订单号", "").isBlank()
                    || !row.getOrDefault("订单提交时间", "").isBlank()).count();
            long successful = rows.stream().filter(row -> "交易成功".equals(row.get("订单状态"))).count();
            assertThat(sheet.getLastRowNum()).isEqualTo(336);
            assertThat(rows).hasSize(336);
            assertThat(groups).isEqualTo(300);
            assertThat(successful).isEqualTo(264);
            assertThat(rows.size() - groups).isEqualTo(36);
        }
        for (String rule : List.of("cat_litter", "cat_food", "tissue", "laundry_detergent")) {
            track(rule, baseUnit(rule));
        }
        var web = online.preview(Base64.getEncoder().encodeToString(input), "xlsx", "p1-web");
        var statuses = web.rows().stream().collect(Collectors.groupingBy(OnlineImportRow::normalizationStatus,
                TreeMap::new, Collectors.counting()));
        assertThat(web.rows()).hasSize(300);
        assertThat(web.skippedRows()).isEqualTo(36);
        for (int rowNumber : List.of(41, 44)) {
            var row = web.rows().stream().filter(r -> r.rowNumber() == rowNumber).findFirst().orElseThrow();
            assertThat(row.normalizationStatus()).isNotEqualTo("EXCLUDED");
            assertThat(row.reviewIntake()).isTrue();
            assertThat(row.amount()).isEqualTo(rowNumber == 41 ? 61.82 : 119.30);
            assertThat(row.quantity()).isEqualTo(rowNumber == 41 ? 4800D : 40D);
        }
        var selected = web.rows().stream().filter(row -> row.selected() || row.reviewIntake()).map(this::select).toList();
        var webResult = online.commit(selected);
        var fileResult = files.importFile(original, "p1-file");
        assertThat(webResult.savedRows()).hasSize(300);
        assertThat(fileResult.importedCount()).isEqualTo(300);
        assertThat(count("""
                SELECT count(*) FROM purchase_records p
                JOIN order_import_sources s ON s.purchase_id=p.id
                JOIN review_items v ON v.record_id=p.id
                WHERE v.reason_code='ORDER_PAYMENT_STAGE_REVIEW' AND v.status='pending'
                  AND s.source_row IN (41,44) AND s.source_product_amount IS p.total_amount
                """)).isEqualTo(4);
        assertThat(webResult.feedback().getPending()).isEqualTo(fileResult.getFeedback().getPending());
        assertThat(webResult.feedback().getAutomaticallyNormalized()).isEqualTo(fileResult.getFeedback().getAutomaticallyNormalized());
        assertThat(webResult.feedback().getExcluded()).isEqualTo(fileResult.getFeedback().getExcluded());
        assertThat(webResult.feedback().getEstimates()).allMatch(e -> e.state() != State.FAILED);
        assertThat(fileResult.getFeedback().getEstimates()).allMatch(e -> e.state() != State.FAILED);
        assertThat(statuses).containsExactlyInAnyOrderEntriesOf(Map.of("CANDIDATE", 53L, "EXCLUDED", 55L,
                "PARSE_FAILED", 1L, "UNKNOWN", 191L));
        assertThat(webResult.feedback().getPending()).isEqualTo(245);
        assertThat(webResult.feedback().getExcluded()).isEqualTo(55);
        assertThat(review.queue(true).counts().excluded()).isEqualTo(110);
        assertThat(review.queue(false).counts().pending()).isEqualTo(490);
        var garments = review.queue(true).groups().stream().flatMap(group -> group.rows().stream())
                .filter(row -> "automatic".equals(row.exclusionMode()) && row.pendingReasons() == null
                        && "服饰类商品".equals(row.exclusionReason())).toList();
        assertThat(garments).hasSize(104);
        var legacyExclusions = web.rows().stream().filter(row -> (row.productName() + " " + row.sku())
                .matches("(?s).*(酒店(?:住宿|预订|代订)|电影票|火车票|飞机票|赠品|试用装|非卖品|定金|尾款|补差价|邮费|礼品卡|充值|虚拟权益).*"))
                .toList();
        assertThat(legacyExclusions).hasSize(16);
        assertThat(legacyExclusions.stream().filter(row -> "EXCLUDED".equals(row.normalizationStatus())).count()).isEqualTo(3);
        var sample = garments.stream().filter(row -> "p1-web".equals(row.owner())).findFirst().orElseThrow();
        var originalSource = jdbc.queryForMap("SELECT * FROM order_import_sources WHERE purchase_id=?", sample.id());
        assertThat(review.apply(reopen(List.of(sample.id()))).updated()).isEqualTo(1);
        assertThat(review.apply(reopen(List.of(sample.id()))).updated()).isZero();
        assertThat(jdbc.queryForMap("SELECT * FROM order_import_sources WHERE purchase_id=?", sample.id())).isEqualTo(originalSource);
        assertThat(jdbc.queryForObject("SELECT decision FROM purchase_records WHERE id=?", String.class, sample.id()))
                .isEqualTo("exclude");
        assertThat(online.commit(selected).duplicateRows()).hasSize(300);
        assertThat(files.importFile(original, "p1-file").getFeedback().getDuplicate()).isEqualTo(300);
        assertThat(count("SELECT count(*) FROM inventory_receipts")).isZero();
        for (var item : Map.of("online", webResult.feedback(), "file", fileResult.getFeedback()).entrySet()) {
            var stats = item.getValue();
            System.out.printf("P1_EXCEL %s statuses=%s saved=%d automatic=%d review=%d excluded=%d estimates=%s%n",
                    item.getKey(), statuses, stats.getSaved(), stats.getAutomaticallyNormalized(), stats.getPending(),
                    stats.getExcluded(), stats.getEstimates().stream().map(e -> e.state().name() + ':' + e.sampleCount()).toList());
        }

        var groupRows = review.queue(false).groups().stream()
                .filter(group -> group.candidates().contains("猫砂") && "p1-web".equals(group.rows().get(0).owner()))
                .map(group -> group.rows().stream().filter(row -> row.amount() != null && row.amount() > 0
                        && row.quantity() != null && "kg".equals(row.unit())
                        && "PRODUCT_NAME_NORMALIZATION_REVIEW".equals(row.pendingReasons())).toList())
                .filter(rows -> rows.stream().map(row -> row.purchaseDate().substring(0, 10)).distinct().count() > 1)
                .findFirst().orElseThrow();
        jdbc.update("""
                INSERT INTO normalization_rules(rule_code,normalized_name,category,standard_unit,unit_family,created_at,updated_at)
                VALUES ('p1_real_group','回归样本标准品','宠物用品','kg','weight',datetime('now'),datetime('now'))
                """);
        try {
            long tracked = track("p1_real_group", "g");
            var ids = groupRows.stream().map(row -> row.id()).toList();
            var confirmation = review.apply(new ImportReviewService.Command(ids, "confirm", "p1_real_group", true, null, null));
            assertThat(confirmation.updated()).isEqualTo(ids.size());
            assertThat(confirmation.feedback().getEstimates()).singleElement()
                    .satisfies(estimate -> {
                        assertThat(estimate.state()).isEqualTo(State.READY);
                        assertThat(estimate.reminderDate()).isNotNull();
                        System.out.printf("P1_EXCEL_REVIEW confirmed=%d intervals=%d%n", ids.size(), estimate.sampleCount());
                    });
            assertThat(inventory.find(tracked)).containsEntry("current_quantity", "10000");
        } finally {
            clear();
            jdbc.update("DELETE FROM normalization_rules WHERE rule_code='p1_real_group'");
        }
    }

    private void seedAlias(String owner, String title, String sku, String rule) {
        var training = preview(HEADER + row("TRAIN-1", title, sku, "1", "2000-01-01"), owner).get(0);
        online.commit(List.of(select(training)));
        long id = jdbc.queryForObject("SELECT max(id) FROM purchase_records", Long.class);
        review.apply(new ImportReviewService.Command(List.of(id), "confirm", rule, true, null, null));
        // Keep the confirmed alias available without adding a dated event to the estimate under test.
        jdbc.update("UPDATE purchase_records SET order_time=NULL WHERE id=?", id);
    }

    private String baseUnit(String rule) {
        return switch (rule) {
            case "tissue" -> "抽";
            case "laundry_detergent" -> "ml";
            default -> "g";
        };
    }

    private long track(String rule, String unit) {
        long product = jdbc.queryForObject("SELECT id FROM normalization_rules WHERE rule_code=?", Long.class, rule);
        long id = inventory.create(product, "10000", unit, ClockUtils.nowText());
        timeline.confirm(id, new BigDecimal("10000"));
        return id;
    }

    private void beginCountingRefreshes() {
        jdbc.execute("CREATE TABLE p1_refresh_audit(id INTEGER NOT NULL)");
        jdbc.execute("CREATE TRIGGER p1_refresh_insert AFTER INSERT ON replenishment_predictions "
                + "BEGIN INSERT INTO p1_refresh_audit VALUES(NEW.inventory_item_id); END");
        jdbc.execute("CREATE TRIGGER p1_refresh_update AFTER UPDATE ON replenishment_predictions "
                + "BEGIN INSERT INTO p1_refresh_audit VALUES(NEW.inventory_item_id); END");
    }

    private void endCountingRefreshes() {
        jdbc.execute("DROP TRIGGER p1_refresh_update");
        jdbc.execute("DROP TRIGGER p1_refresh_insert");
        jdbc.execute("DROP TABLE p1_refresh_audit");
    }

    private com.jtxw.familyagent.infrastructure.persistence.ReviewItemRepository.ImportReviewRow reviewRow(int sourceRow) {
        return review.queue(true).groups().stream().flatMap(group -> group.rows().stream())
                .filter(row -> Objects.equals(row.sourceRow(), sourceRow)).findFirst().orElseThrow();
    }

    private ImportReviewService.Command reopen(List<Long> ids) {
        return new ImportReviewService.Command(ids, "reopen", null, false, null, null);
    }

    private ImportReviewService.Command confirm(List<Long> ids) {
        return new ImportReviewService.Command(ids, "confirm", "cat_litter", true, null, null);
    }

    private OnlineImportRow select(OnlineImportRow row) {
        return new OnlineImportRow(row.rowNumber(), row.productName(), row.normalizedName(), row.sku(), row.amount(),
                row.quantity(), row.unit(), row.platform(), row.purchaseDate(), row.owner(), row.shopName(), true,
                row.warnings(), row.importToken());
    }

    private List<OnlineImportRow> preview(String csv, String owner) {
        return online.preview(Base64.getEncoder().encodeToString(csv.getBytes(StandardCharsets.UTF_8)), "csv", owner).rows();
    }

    private static String row(String id, String title, String sku, String count, String date) {
        return listingRow(id, title, sku, count, date, "https://item.taobao.com/item.htm?id=" + Integer.toUnsignedString(title.hashCode()));
    }

    private static String listingRow(String id, String title, String sku, String count, String date, String link) {
        return String.join(",", id,date,"交易成功","测试店",title,link,sku,count,"20",
                "2".equals(count) ? "40" : "20","0") + "\n";
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }
}
