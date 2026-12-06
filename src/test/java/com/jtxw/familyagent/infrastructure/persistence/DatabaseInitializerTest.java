package com.jtxw.familyagent.infrastructure.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @Author: jtxw
 * @Date: 2026/06/07 15:10:28
 * @Description: 数据库初始化兼容性测试，覆盖老库字段补齐、规则表和归一化 LLM 通用任务表创建场景。
 */
class DatabaseInitializerTest {
    @Test
    void shouldAddManualRecordSourceColumnsForLegacyPurchaseRecordsTable() throws Exception {
        Path dir = Path.of("target", "database-initializer-test");
        Files.createDirectories(dir);
        Path db = dir.resolve("legacy-purchase-records.sqlite");
        Files.deleteIfExists(db);
        Files.deleteIfExists(Path.of(db + "-shm"));
        Files.deleteIfExists(Path.of(db + "-wal"));

        DataSource dataSource = new DriverManagerDataSource("jdbc:sqlite:" + db);
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        jdbcTemplate.execute("""
                CREATE TABLE purchase_records (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    batch_id INTEGER,
                    order_time TEXT,
                    platform TEXT,
                    owner TEXT,
                    product_name TEXT NOT NULL,
                    normalized_name TEXT NOT NULL,
                    sku TEXT,
                    category TEXT,
                    sub_category TEXT,
                    quantity REAL,
                    unit TEXT,
                    total_amount REAL,
                    product_amount REAL,
                    paid_amount REAL,
                    shipping_fee REAL,
                    amount_source TEXT DEFAULT 'paid_amount',
                    unit_price REAL,
                    currency TEXT DEFAULT 'CNY',
                    decision TEXT DEFAULT 'include',
                    is_duplicate INTEGER DEFAULT 0,
                    dedupe_status TEXT DEFAULT 'unique',
                    source_file TEXT,
                    created_at TEXT NOT NULL
                )
                """);

        new DatabaseInitializer(jdbcTemplate).initialize();

        List<String> columns = jdbcTemplate.queryForList("PRAGMA table_info(purchase_records)")
                .stream()
                .map(row -> String.valueOf(row.get("name")))
                .toList();
        assertThat(columns).contains("shop_name", "note", "source_text");
    }

    @Test
    void addsImportProvenanceIdempotentlyToAnExistingDatabase(@org.junit.jupiter.api.io.TempDir Path temp) {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("existing.sqlite")));
        var initializer = new DatabaseInitializer(jdbc);
        initializer.initialize();
        for (String table : List.of("order_import_sources", "order_import_amounts", "order_import_files")) {
            jdbc.execute("DROP TABLE " + table);
        }
        jdbc.update("""
                INSERT INTO purchase_records(product_name, normalized_name, total_amount, product_amount, paid_amount, created_at)
                VALUES ('历史商品','历史商品',5,7,4,'2026-05-01')
                """);
        initializer.initialize();
        initializer.initialize();
        assertThat(jdbc.queryForList("SELECT name FROM sqlite_master WHERE type='table' AND name LIKE 'order_import_%'", String.class))
                .containsExactlyInAnyOrder("order_import_sources", "order_import_amounts", "order_import_files");
        assertThat(jdbc.queryForMap("SELECT total_amount, product_amount, paid_amount FROM purchase_records"))
                .containsEntry("total_amount", 5D).containsEntry("product_amount", 7D).containsEntry("paid_amount", 4D);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_import_sources", Integer.class)).isZero();
    }

    @Test
    void preservesP0SourceRowsWhenAddingOriginalProductTitleAndIdentity(@org.junit.jupiter.api.io.TempDir Path temp) {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + temp.resolve("p0.sqlite")));
        var initializer = new DatabaseInitializer(jdbc);
        initializer.initialize();
        jdbc.execute("ALTER TABLE order_import_sources DROP COLUMN source_product_name");
        jdbc.execute("ALTER TABLE order_import_sources DROP COLUMN source_identity_key");
        jdbc.execute("ALTER TABLE order_import_sources DROP COLUMN source_order_time");
        jdbc.update("INSERT INTO purchase_records(id,product_name,normalized_name,created_at) VALUES (1,'历史商品','历史商品','2026-05-01')");
        jdbc.update("""
                INSERT INTO order_import_sources(purchase_id,file_key,source_row,reliable,occurrences,source_sku)
                VALUES (1,'legacy-file',4,0,1,'规格')
                """);
        initializer.initialize();
        initializer.initialize();
        assertThat(jdbc.queryForMap("SELECT file_key, source_row, source_sku, source_product_name, source_identity_key, source_order_time FROM order_import_sources"))
                .containsEntry("file_key", "legacy-file").containsEntry("source_row", 4)
                .containsEntry("source_sku", "规格").containsEntry("source_product_name", null)
                .containsEntry("source_identity_key", null).containsEntry("source_order_time", null);
    }

    @Test
    void shouldNotCreateLegacyLearningTablesForNewDatabase() throws Exception {
        Path dir = Path.of("target", "database-initializer-test");
        Files.createDirectories(dir);
        Path db = dir.resolve("no-legacy-learning-tables.sqlite");
        Files.deleteIfExists(db);
        Files.deleteIfExists(Path.of(db + "-shm"));
        Files.deleteIfExists(Path.of(db + "-wal"));

        DataSource dataSource = new DriverManagerDataSource("jdbc:sqlite:" + db);
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);

        new DatabaseInitializer(jdbcTemplate).initialize();

        List<String> tables = jdbcTemplate.queryForList("""
                SELECT name FROM sqlite_master WHERE type = 'table'
                """, String.class);
        assertThat(tables)
                .doesNotContain("product_" + "aliases", "product_negative_" + "aliases")
                .contains("normalization_rules", "normalization_rule_keywords");
    }

    @Test
    void shouldCreateNormalizationLlmTaskTable() throws Exception {
        Path dir = Path.of("target", "database-initializer-test");
        Files.createDirectories(dir);
        Path db = dir.resolve("normalization-llm-tasks.sqlite");
        Files.deleteIfExists(db);
        Files.deleteIfExists(Path.of(db + "-shm"));
        Files.deleteIfExists(Path.of(db + "-wal"));

        DataSource dataSource = new DriverManagerDataSource("jdbc:sqlite:" + db);
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);

        new DatabaseInitializer(jdbcTemplate).initialize();

        List<String> columns = jdbcTemplate.queryForList("PRAGMA table_info(normalization_llm_tasks)")
                .stream()
                .map(row -> String.valueOf(row.get("name")))
                .toList();
        assertThat(columns).contains("id", "task_type", "status", "batch_id", "limit_count",
                "candidate_count", "suggested_operation_count", "error_message", "created_at", "updated_at");
    }

    @Test
    void shouldNotCreateOldNormalizationLlmTablesForNewDatabase() throws Exception {
        Path dir = Path.of("target", "database-initializer-test");
        Files.createDirectories(dir);
        Path db = dir.resolve("no-old-normalization-llm-tables.sqlite");
        Files.deleteIfExists(db);
        Files.deleteIfExists(Path.of(db + "-shm"));
        Files.deleteIfExists(Path.of(db + "-wal"));

        DataSource dataSource = new DriverManagerDataSource("jdbc:sqlite:" + db);
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);

        new DatabaseInitializer(jdbcTemplate).initialize();

        List<String> tables = jdbcTemplate.queryForList("""
                SELECT name FROM sqlite_master WHERE type = 'table'
                """, String.class);
        assertThat(tables)
                .contains("normalization_llm_tasks")
                .doesNotContain("normalization_" + "suggestions", "normalization_" + "analysis_tasks");
    }
}
