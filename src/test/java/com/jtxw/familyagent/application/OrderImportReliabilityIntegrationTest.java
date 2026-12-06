package com.jtxw.familyagent.application;

import com.jtxw.familyagent.domain.model.OnlineImportRow;
import com.jtxw.familyagent.infrastructure.persistence.DatabaseInitializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;

/**
 * @Author: jtxw
 * @Date: 2026/12/06 15:32:08
 * @Description: 验证订单导入的跨入口查重、金额处理、并发提交和事务回滚
 */
@SpringBootTest(properties = {
        "spring.config.import=optional:classpath:order-import-reliability-no-env.properties",
        "family-agent.normalization.llm.enabled=false",
        "family-agent.parse-order-image.model.enabled=false",
        "family-agent.parse-order-image.local-ocr.enabled=false"
})
class OrderImportReliabilityIntegrationTest {
    private static final String DATABASE_URL = "jdbc:sqlite:./target/order-import-reliability-" + UUID.randomUUID() + ".sqlite";
    private static final String HEADER = "订单号,子订单编号,订单提交时间,订单状态,店铺名称,商品名称,商品链接,型号款式,商品数量,商品金额,实付金额,运费\n";

    @Autowired private OnlineOrderImportService online;
    @Autowired private ImportApplicationService fileImport;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DatabaseInitializer initializer;
    @TempDir private Path temp;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        registry.add("spring.datasource.url", () -> DATABASE_URL);
        registry.add("family-agent.order-import.hmac-key", () -> Base64.getEncoder().encodeToString(key));
    }

    @BeforeEach
    void clearTestData() {
        for (String table : List.of("order_import_sources", "order_import_amounts", "order_import_files",
                "review_items", "purchase_records", "raw_import_batches")) {
            jdbc.update("DELETE FROM " + table);
        }
    }

    @Test
    void replaysExactFilesAndSkipsReliableOverlapsAcrossEntrypoints() throws Exception {
        String a = HEADER + main("ORDER-101", "CHILD-101", "猫砂", "4.5kg", 1, 20, 50)
                + continuation("CHILD-102", "其他商品", "1件", 30)
                + main("ORDER-102", "CHILD-201", "猫砂", "4.5kg", 1, 30, 30);
        String b = HEADER + main("ORDER-101", "CHILD-101", "猫砂", "4.5kg", 1, 20, 50)
                + main("ORDER-102", "CHILD-201", "猫砂", "4.5kg", 1, 30, 30)
                + main("ORDER-103", "CHILD-301", "猫砂", "4.5kg", 1, 30, 30);
        Path aFile = csv("a", a);
        var first = fileImport.importFile(aFile, "audit");
        int firstReviews = count("review_items");
        var replay = fileImport.importFile(csv("same-content", a), "audit");
        assertThat(first.importedCount()).isEqualTo(3);
        assertThat(replay.batchId()).isEqualTo(first.batchId());
        assertThat(replay.importedCount()).isZero();
        assertThat(count("raw_import_batches")).isEqualTo(1);
        assertThat(count("review_items")).isEqualTo(firstReviews);

        var rows = preview(b, "audit");
        var commit = online.commit(rows.stream().map(row -> confirm(row, row.amount())).toList());
        assertThat(commit.duplicateRows()).containsExactly(2, 3);
        assertThat(commit.savedRows()).containsExactly(4);
        assertThat(count("purchase_records")).isEqualTo(4);
        assertThat(count("review_items")).isEqualTo(firstReviews + 1); // Only the fresh, unconfirmed listing generates review.
        var allKnown = fileImport.importFile(csv("b", b), "audit");
        assertThat(allKnown.importedCount()).isZero();
        assertThat(allKnown.batchId()).isZero();
        assertThat(count("raw_import_batches")).isEqualTo(1);
    }

    @Test
    void preservesRepeatedItemsAndReviewsOverlapsWithoutAStableSubOrder() throws Exception {
        String a = HEADER + main("ORDER-101", "", "猫砂", "4.5kg", 1, 20, 40)
                + continuation("", "猫砂", "4.5kg", 20);
        String b = HEADER + main("ORDER-101", "", "猫砂", "4.5kg", 1, 20, 40);
        assertThat(fileImport.importFile(csv("a", a), "audit").importedCount()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM review_items WHERE reason_code='DUPLICATE_ORDER'", Integer.class)).isZero();
        var row = preview(b, "audit").get(0);
        assertThat(row.selected()).isFalse();
        var result = online.commit(List.of(confirm(row, row.amount())));
        assertThat(result.savedRows()).containsExactly(2);
        assertThat(result.duplicateRows()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM review_items WHERE reason_code='DUPLICATE_ORDER'", Integer.class))
                .isEqualTo(1);
        assertThat(online.commit(List.of(confirm(row, row.amount()))).duplicateRows()).containsExactly(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM purchase_records WHERE is_duplicate=0", Integer.class))
                .isEqualTo(2);
        assertThat(count("purchase_records")).isEqualTo(3);
    }

    @Test
    void concurrentOnlineAndFileSubmissionsSaveOneCopy() throws Exception {
        String contents = HEADER + main("ORDER-101", "CHILD-101", "猫砂", "4.5kg", 1, 20, 20);
        Path path = csv("concurrent", contents);
        var rows = preview(contents, "audit");
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(4);
        try {
            var futures = IntStream.range(0, 4).mapToObj(index -> workers.submit(() -> {
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test start timeout");
                return index % 2 == 0 ? fileImport.importFile(path, "audit").importedCount()
                        : online.commit(rows.stream().map(row -> confirm(row, row.amount())).toList()).savedRows().size();
            })).toList();
            start.countDown();
            int saved = 0;
            for (var future : futures) saved += future.get(20, TimeUnit.SECONDS);
            assertThat(saved).isEqualTo(1);
        } finally {
            workers.shutdownNow();
        }
        assertThat(count("purchase_records")).isEqualTo(1);
        assertThat(count("review_items")).isEqualTo(1);
        assertThat(count("raw_import_batches")).isLessThanOrEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"second purchase", "first review", "complete batch"})
    void fileImportRollsBackEveryWriteAndCanRetry(String fault) throws Exception {
        String trigger = switch (fault) {
            case "second purchase" -> "BEFORE INSERT ON purchase_records WHEN (SELECT count(*) FROM purchase_records) = 1";
            case "first review" -> "BEFORE INSERT ON review_items";
            default -> "BEFORE UPDATE ON raw_import_batches WHEN NEW.status = 'completed'";
        };
        Path file = csv("fault", HEADER + main("ORDER-101", "CHILD-101", "无匹配商品", "1件", 1, 20, 20)
                + main("ORDER-102", "CHILD-201", "猫砂", "4.5kg", 1, 30, 30));
        jdbc.execute("CREATE TRIGGER audit_failure " + trigger + " BEGIN SELECT RAISE(ABORT, 'injected test failure'); END");
        try {
            assertThatThrownBy(() -> fileImport.importFile(file, "audit")).isInstanceOf(DataAccessException.class);
            for (String table : List.of("raw_import_batches", "purchase_records", "review_items", "order_import_sources",
                    "order_import_files", "order_import_amounts")) assertThat(count(table)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER audit_failure");
        }
        assertThat(fileImport.importFile(file, "audit").importedCount()).isEqualTo(2);
        assertThat(count("review_items")).isPositive();
        assertThat(jdbc.queryForList("SELECT status FROM raw_import_batches", String.class)).containsExactly("completed");
        assertThat(fileImport.importFile(file, "audit").importedCount()).isZero();
    }

    @Test
    void onlineConfirmationRetainsSourceAmountsAndRejectsForgedProvenance() throws Exception {
        var row = preview(HEADER + main("ORDER-101", "CHILD-101", "猫砂", "4.5kg", 1, 29, 20), "audit").get(0);
        var edited = confirm(row, 18D);
        var forged = new OnlineImportRow(edited.rowNumber(), edited.productName(), edited.normalizedName(), edited.sku(),
                edited.amount(), edited.quantity(), edited.unit(), edited.platform(), edited.purchaseDate(), edited.owner(),
                edited.shopName(), true, List.of(), edited.importToken() + "x");
        assertThatThrownBy(() -> online.commit(List.of(forged))).isInstanceOf(IllegalArgumentException.class);
        assertThat(count("purchase_records")).isZero();

        online.commit(List.of(edited));
        initializer.initialize();
        assertThat(jdbc.queryForMap("SELECT total_amount, product_amount, paid_amount, amount_source FROM purchase_records"))
                .containsEntry("total_amount", 18D).containsEntry("product_amount", 29D).containsEntry("paid_amount", 20D)
                .containsEntry("amount_source", "online_import_confirmed");
        assertThat(jdbc.queryForObject("SELECT order_paid FROM order_import_amounts", Double.class)).isEqualTo(20D);
    }

    @Test
    void expandsPurchaseCountOnceAndLeavesComplexSpecificationsForReview() throws Exception {
        String contents = HEADER + main("ORDER-101", "CHILD-101", "猫砂", "4.5kg", 2, 20, 40)
                + main("ORDER-102", "CHILD-201", "猫砂", "4.5kg*2包", 1, 30, 30)
                + main("ORDER-103", "CHILD-301", "洗衣液", "2L", 2, 30, 60)
                + main("ORDER-104", "CHILD-401", "洗衣液", "2kg+500g*6袋", 1, 30, 30);
        var rows = preview(contents, "web");
        assertThat(rows).extracting(OnlineImportRow::quantity).containsExactly(9D, 9D, 4D, null);
        assertThat(rows.get(3).selected()).isFalse();
        assertThat(online.commit(rows.stream().limit(3).map(row -> confirm(row, row.amount())).toList())
                .savedRows()).containsExactly(2, 3, 4);
        fileImport.importFile(csv("quantity", contents), "file");
        assertThat(jdbc.queryForList("SELECT quantity FROM purchase_records WHERE owner='file' ORDER BY id", Double.class))
                .containsExactly(9D, 9D, 4D, null);
        assertThat(jdbc.queryForList("SELECT purchase_count FROM order_import_sources ORDER BY purchase_id", Double.class))
                .containsExactly(2D, 1D, 2D, 2D, 1D, 2D, 1D);
        assertThat(jdbc.queryForList("SELECT single_spec_quantity FROM order_import_sources ORDER BY purchase_id", Double.class))
                .containsExactly(4.5D, 9D, 2D, 4.5D, 9D, 2D, null);
        assertThat(jdbc.queryForObject("SELECT decision FROM purchase_records WHERE owner='file' AND quantity IS NULL", String.class))
                .isEqualTo("exclude");
        assertThat(jdbc.queryForList("SELECT reason_code FROM review_items", String.class)).contains("QUANTITY_UNIT_PARSE_REVIEW");
        assertThat(rows.get(3).quantityPending()).isTrue();
        assertThat(online.commit(List.of(confirm(rows.get(3), rows.get(3).amount()))).savedRows()).containsExactly(5);
        assertThat(jdbc.queryForObject("SELECT decision FROM purchase_records WHERE owner='web' AND quantity IS NULL", String.class))
                .isEqualTo("exclude");
        assertThat(com.jtxw.familyagent.domain.policy.InventoryPolicy.convert(new java.math.BigDecimal("4.5"), "kg", "g", null))
                .isEqualByComparingTo("4500");
        assertThat(com.jtxw.familyagent.domain.policy.InventoryPolicy.convert(new java.math.BigDecimal("2"), "L", "ml", null))
                .isEqualByComparingTo("2000");
    }

    @Test
    void unknownLinePaymentCanBeSavedForReviewWithNullPaidAmount() {
        String contents = HEADER + main("ORDER-501", "CHILD-501", "猫砂", "4.5kg", 1, 20, 20)
                + continuation("CHILD-502", "赠品猫砂", "4.5kg", 1);
        var row = preview(contents, "web").get(1);
        assertThat(row.amountPending()).isTrue();
        assertThat(row.amount()).isNull();
        assertThat(online.commit(List.of(confirm(row, null))).savedRows()).containsExactly(3);
        initializer.initialize();
        assertThat(jdbc.queryForMap("SELECT decision, total_amount, paid_amount, product_amount FROM purchase_records"))
                .containsEntry("decision", "exclude").containsEntry("total_amount", null).containsEntry("paid_amount", null)
                .containsEntry("product_amount", 1D);
        assertThat(jdbc.queryForObject("SELECT order_paid FROM order_import_amounts", Double.class)).isEqualTo(20D);
    }

    @Test
    void zeroActualPaymentRemainsZeroOnBothPaths() throws Exception {
        String contents = HEADER + main("ORDER-501", "CHILD-501", "猫砂", "4.5kg", 1, 20, 0);
        var row = preview(contents, "web").get(0);
        assertThat(row.selected()).isFalse();
        online.commit(List.of(confirm(row, row.amount())));
        fileImport.importFile(csv("zero", contents), "file");
        assertThat(jdbc.queryForList("SELECT paid_amount FROM purchase_records ORDER BY id", Double.class)).containsExactly(0D, 0D);
        assertThat(jdbc.queryForList("SELECT total_amount FROM purchase_records ORDER BY id", Double.class)).containsExactly(20D, 20D);
        assertThat(jdbc.queryForList("SELECT decision FROM purchase_records ORDER BY id", String.class)).containsOnly("exclude");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FAMILY_AGENT_TEST_REAL_ORDER_XLSX", matches = ".+")
    void originalWorkbookRegressesBothAllocationGroupsAndReplay() throws Exception {
        Path original = Path.of(System.getenv("FAMILY_AGENT_TEST_REAL_ORDER_XLSX"));
        byte[] bytes = Files.readAllBytes(original);
        var p = online.preview(Base64.getEncoder().encodeToString(bytes), "xlsx", "audit-online");
        assertThat(p.rows().size()).isEqualTo(300);
        assertThat(p.skippedRows()).isEqualTo(36);
        assertThat(p.rows().stream().filter(r -> r.rowNumber() == 11 || r.rowNumber() == 73 || r.rowNumber() == 307)
                .map(OnlineImportRow::quantity).toList()).containsExactly(4.5D, 9D, null);
        try (var workbook = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(bytes));
             var changed = new java.io.ByteArrayOutputStream()) {
            workbook.getSheetAt(0).getRow(10).getCell(7).setCellValue("2");
            workbook.write(changed);
            var modified = online.preview(Base64.getEncoder().encodeToString(changed.toByteArray()), "xlsx", "audit-online");
            assertThat(modified.rows().stream().filter(r -> r.rowNumber() == 11)
                    .map(OnlineImportRow::quantity).toList()).containsExactly(9D);
        }
        assertThat(p.rows().stream().filter(row -> row.rowNumber() == 231 || row.rowNumber() == 312)
                .map(OnlineImportRow::amount).toList()).containsExactly(null, null);
        var selected = p.rows().stream().filter(row -> row.selected() || row.reviewIntake())
                .map(row -> confirm(row, row.amount())).toList();
        assertThat(online.commit(selected).savedRows()).hasSize(300);
        assertThat(online.commit(selected).savedRows()).isEmpty();

        var result = fileImport.importFile(original, "audit-file");
        assertThat(result.importedCount()).isEqualTo(300);
        assertThat(fileImport.importFile(original, "audit-file").importedCount()).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT sum(p.paid_amount) FROM purchase_records p JOIN order_import_sources s ON p.id=s.purchase_id
                WHERE p.owner='audit-file' AND s.source_row BETWEEN 230 AND 231
                """, Double.class)).isEqualTo(123.83D);
        assertThat(jdbc.queryForObject("""
                SELECT round(sum(p.paid_amount),2) FROM purchase_records p JOIN order_import_sources s ON p.id=s.purchase_id
                WHERE p.owner='audit-file' AND s.source_row BETWEEN 309 AND 312
                """, Double.class)).isEqualTo(207.71D);
        assertThat(jdbc.queryForObject("""
                SELECT sum(p.shipping_fee) FROM purchase_records p JOIN order_import_sources s ON p.id=s.purchase_id
                WHERE p.owner='audit-file' AND s.source_row BETWEEN 230 AND 231
                """, Double.class)).isEqualTo(9.90D);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_import_amounts a WHERE EXISTS "
                + "(SELECT 1 FROM order_import_sources s JOIN purchase_records p ON p.id=s.purchase_id "
                + "WHERE a.file_key=s.file_key AND p.owner='audit-file')", Integer.class)).isEqualTo(264);
        assertThat(count("raw_import_batches")).isEqualTo(1);
    }

    private Path csv(String name, String text) throws Exception {
        return Files.writeString(temp.resolve(name + ".csv"), text, StandardCharsets.UTF_8);
    }

    private List<OnlineImportRow> preview(String contents, String owner) {
        return online.preview(Base64.getEncoder().encodeToString(contents.getBytes(StandardCharsets.UTF_8)), "csv", owner).rows();
    }

    private OnlineImportRow confirm(OnlineImportRow row, Double amount) {
        return new OnlineImportRow(row.rowNumber(), row.productName(), row.normalizedName(), row.sku(), amount,
                row.quantity(), row.unit(), row.platform(), row.purchaseDate(), row.owner(), row.shopName(), true,
                List.of(), row.importToken());
    }

    private static String main(String order, String child, String name, String sku, int count, int product, int paid) {
        return String.join(",", order, child, "2026-10-01 12:00:00", "交易成功", "测试店铺", name,
                "https://item.taobao.com/item.htm?id=123", sku, String.valueOf(count), String.valueOf(product),
                String.valueOf(paid), "0") + "\n";
    }

    private static String continuation(String child, String name, String sku, int amount) {
        return String.join(",", "", child, "", "", "", name, "https://item.taobao.com/item.htm?id=123", sku, "1",
                String.valueOf(amount), "", "") + "\n";
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Integer.class);
    }
}
