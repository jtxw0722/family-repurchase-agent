package com.jtxw.familyagent.infrastructure.persistence;

import com.jtxw.familyagent.common.ClockUtils;
import com.jtxw.familyagent.domain.model.NormalizationRuleSuggestionCandidate;
import com.jtxw.familyagent.domain.model.PurchaseRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 17:32:01
 * @Description: 购买记录仓储，负责订单明细的写入和价格统计查询。
 */
@Repository
public class PurchaseRecordRepository {
    /** 购买记录数据库访问模板，不允许为空。 */
    private final JdbcTemplate jdbcTemplate;

    /**
     * 创建购买记录仓储，不执行读写。
     *
     * @param jdbcTemplate 数据库访问模板，不允许为空
     */
    public PurchaseRecordRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 保存标准化后的购买记录。
     *
     * @param record 购买记录
     * @return 新增记录 ID
     */
    public long save(PurchaseRecord record) {
        String sql = """
                INSERT INTO purchase_records(
                    batch_id, order_time, platform, owner, product_name, normalized_name, sku,
                    category, sub_category, quantity, unit, total_amount, product_amount, paid_amount,
                    shipping_fee, amount_source, unit_price, currency, decision, is_duplicate,
                    dedupe_status, source_file, shop_name, note, source_text, normalization_rule, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            ps.setObject(1, record.batchId());
            ps.setObject(2, record.orderTime());
            ps.setObject(3, record.platform());
            ps.setObject(4, record.owner());
            ps.setObject(5, record.productName());
            ps.setObject(6, record.normalizedName());
            ps.setObject(7, record.sku());
            ps.setObject(8, record.category());
            ps.setObject(9, record.subCategory());
            ps.setObject(10, record.quantity());
            ps.setObject(11, record.unit());
            ps.setObject(12, record.totalAmount());
            ps.setObject(13, record.productAmount());
            ps.setObject(14, record.paidAmount());
            ps.setObject(15, record.shippingFee());
            ps.setObject(16, record.amountSource());
            ps.setObject(17, record.unitPrice());
            ps.setObject(18, record.currency());
            ps.setObject(19, record.decision());
            ps.setObject(20, record.duplicate() ? 1 : 0);
            ps.setObject(21, record.dedupeStatus());
            ps.setObject(22, record.sourceFile());
            ps.setObject(23, record.shopName());
            ps.setObject(24, record.note());
            ps.setObject(25, record.sourceText());
            ps.setObject(26, record.normalizationRule());
            ps.setObject(27, ClockUtils.nowText());
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("无法获取新建 purchase_records ID");
        }
        return key.longValue();
    }

    /**
     * 判断本地数据库中是否已存在相同订单。
     *
     * <p>该查询使用订单时间、平台、归属人、归一化商品名、SKU、数量、单位、
     * 当前统计金额和币种做精确匹配，不按来源文件或导入批次区分。</p>
     *
     * @param record 待检查的购买记录
     * @return 是否已存在相同订单
     */
    public boolean existsDuplicate(PurchaseRecord record) {
        // 字符字段使用 COALESCE 做空值安全比较，数值字段保留 NULL 与 NULL 等价
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM purchase_records
                WHERE COALESCE(order_time, '') = COALESCE(?, '')
                  AND COALESCE(platform, '') = COALESCE(?, '')
                  AND lower(COALESCE(owner, '')) = lower(COALESCE(?, ''))
                  AND COALESCE(normalized_name, '') = COALESCE(?, '')
                  AND COALESCE(sku, '') = COALESCE(?, '')
                  AND (quantity = ? OR (quantity IS NULL AND ? IS NULL))
                  AND COALESCE(unit, '') = COALESCE(?, '')
                  AND (total_amount = ? OR (total_amount IS NULL AND ? IS NULL))
                  AND COALESCE(currency, '') = COALESCE(?, '')
                """, Integer.class,
                record.orderTime(), record.platform(), record.owner(), record.normalizedName(), record.sku(),
                record.quantity(), record.quantity(), record.unit(), record.totalAmount(), record.totalAmount(),
                record.currency());
        return count != null && count > 0;
    }

    /**
     * 只读查询截图候选在同一归属人、购买日和实付金额下的历史记录，商品与订单号由领域策略进一步核对。
     *
     * @param owner 归属人，不允许为空，忽略首尾空格及英文大小写
     * @param purchaseDay 购买日期，格式 yyyy-MM-dd，不允许为空
     * @param amount 实付金额，单位元，不允许为空
     * @return 可能匹配的历史记录，包含已排除统计的记录；不会新增、更新记录或改变统计状态
     */
    public List<PurchaseRecord> findOrderImageMatches(String owner, String purchaseDay, Double amount) {
        return jdbcTemplate.query("""
                SELECT * FROM purchase_records
                WHERE lower(trim(COALESCE(owner, ''))) = lower(trim(?))
                  AND substr(order_time, 1, 10) = ?
                  AND total_amount = ?
                  AND upper(COALESCE(currency, 'CNY')) = 'CNY'
                ORDER BY id DESC
                """, rowMapper(), owner, purchaseDay, amount);
    }

    /**
     * 根据 ID 查询购买记录。
     *
     * @param id 购买记录 ID
     * @return 购买记录
     */
    public Optional<PurchaseRecord> findById(long id) {
        List<PurchaseRecord> records = jdbcTemplate.query("SELECT * FROM purchase_records WHERE id = ?",
                rowMapper(), id);
        return records.stream().findFirst();
    }

    /**
     * 查询指定导入批次内的购买记录。
     *
     * @param batchId 导入批次 ID
     * @return 批次内购买记录列表
     */
    public List<PurchaseRecord> listByBatchId(long batchId) {
        return jdbcTemplate.query("""
                SELECT * FROM purchase_records
                WHERE batch_id = ?
                ORDER BY id
                """, rowMapper(), batchId);
    }

    /**
     * 查询规则维护建议候选商品样本。
     *
     * <p>该查询只返回允许进入 LLM 的脱敏字段，不包含 owner、订单时间、金额、店铺、
     * 来源文件或 sourceText。默认 legacy_fallback 模式只选取未被规则稳定命中的样本。</p>
     *
     * @param batchId         可选导入批次 ID；不为空时只查询该批次
     * @param owner           可选订单归属人；不为空时只查询该 owner
     * @param fullScan        是否显式全量扫描；仅影响调用方校验，查询本身按条件组合执行
     * @param candidateMode   候选模式，legacy_fallback 只查询 fallback 或空规则，all 查询全部
     * @param includeKeywords 包含关键词，命中 product_name 或 sku 任一字段才保留
     * @param excludeKeywords 排除关键词，命中 product_name 或 sku 任一字段则排除
     * @param limit           最大返回条数，调用方已限制上限
     * @return 脱敏后的候选商品样本
     */
    public List<NormalizationRuleSuggestionCandidate> listRuleSuggestionCandidates(Long batchId,
                                                                                   String owner,
                                                                                   boolean fullScan,
                                                                                   String candidateMode,
                                                                                   List<String> includeKeywords,
                                                                                   List<String> excludeKeywords,
                                                                                   int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT product_name, sku, category, sub_category, normalization_rule
                FROM purchase_records
                WHERE 1 = 1
                """);
        List<Object> args = new ArrayList<>();
        if (batchId != null) {
            sql.append(" AND batch_id = ?");
            args.add(batchId);
        }
        if (owner != null && !owner.isBlank()) {
            sql.append(" AND owner = ?");
            args.add(owner.trim());
        }
        if (!"all".equalsIgnoreCase(candidateMode)) {
            sql.append(" AND (normalization_rule IS NULL OR normalization_rule = '' OR normalization_rule = 'legacy_fallback')");
        }
        appendKeywordFilter(sql, args, includeKeywords, false);
        appendKeywordFilter(sql, args, excludeKeywords, true);
        sql.append(" ORDER BY id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> new NormalizationRuleSuggestionCandidate(
                rs.getString("product_name"),
                rs.getString("sku"),
                rs.getString("category"),
                rs.getString("sub_category"),
                safeColumn(rs, "normalization_rule")
        ), args.toArray());
    }

    /**
     * 按当前规则召回词查询归一化规则回填候选购买记录。
     *
     * <p>该查询先通过当前规则 normalizedName 和 include keywords 在 product_name / sku 中预过滤候选，
     * 再按 batchId、owner、legacy fallback 和 exclude 状态缩小范围；最终是否命中指定规则仍由应用层
     * 复用完整规则匹配器判断，不能只依赖 SQL 关键词匹配。</p>
     *
     * @param recallKeywords     当前规则召回词，来自 normalizedName 和 include keywords，不允许为空
     * @param batchId            可选导入批次 ID；为空时不按批次筛选
     * @param owner              可选订单归属人；为空时不按归属人筛选
     * @param onlyLegacyFallback 是否只处理未命中明确规则的记录
     * @param onlyExcluded       是否只处理当前已排除记录
     * @param limit              最大返回条数
     * @return 候选购买记录列表
     */
    public List<PurchaseRecord> listRuleApplyCandidates(List<String> recallKeywords,
                                                        Long batchId,
                                                        String owner,
                                                        boolean onlyLegacyFallback,
                                                        boolean onlyExcluded,
                                                        int limit) {
        if (recallKeywords == null || recallKeywords.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT * FROM purchase_records
                WHERE 1 = 1
                """);
        List<Object> args = new ArrayList<>();
        if (batchId != null) {
            sql.append(" AND batch_id = ?");
            args.add(batchId);
        }
        if (owner != null && !owner.isBlank()) {
            sql.append(" AND owner = ?");
            args.add(owner.trim());
        }
        if (onlyLegacyFallback) {
            sql.append(" AND (normalization_rule IS NULL OR normalization_rule = '' OR normalization_rule = 'legacy_fallback')");
        }
        if (onlyExcluded) {
            sql.append(" AND decision = 'exclude'");
        }
        sql.append(" AND (");
        List<String> keywordConditions = new ArrayList<>();
        for (String keyword : recallKeywords) {
            if (keyword == null || keyword.isBlank()) {
                continue;
            }
            keywordConditions.add("(product_name LIKE ? ESCAPE '\\' OR sku LIKE ? ESCAPE '\\')");
            String likePattern = toLikePattern(keyword);
            args.add(likePattern);
            args.add(likePattern);
        }
        if (keywordConditions.isEmpty()) {
            return List.of();
        }
        sql.append(String.join(" OR ", keywordConditions));
        sql.append(")");
        sql.append(" ORDER BY order_time DESC, id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), rowMapper(), args.toArray());
    }

    /**
     * 将召回关键词转换为 SQL LIKE 参数。
     *
     * @param keyword 召回关键词，允许包含 %、_ 或反斜杠
     * @return 已转义并包裹百分号的 LIKE 参数
     */
    private String toLikePattern(String keyword) {
        return "%" + escapeLikeKeyword(keyword.trim()) + "%";
    }

    /**
     * 查询指定规则的历史样本重算候选记录。
     *
     * <p>该查询只扫描已经纳入价格基准线的 include 记录，并且要求记录已归一化到当前规则编码或当前归一化名称；
     * 不做全表无边界扫描，owner、batchId 和 limit 均由调用方显式控制。</p>
     *
     * @param ruleCode       归一化规则编码，不允许为空
     * @param normalizedName 当前规则归一化商品名称，不允许为空
     * @param batchId        可选导入批次 ID；为空时不按批次筛选
     * @param owner          可选归属人；为空时不按归属人筛选
     * @param limit          最大返回记录数，调用方已限制上限
     * @return 按订单时间和 ID 倒序排列的候选购买记录
     */
    public List<PurchaseRecord> listRuleRecheckCandidates(String ruleCode,
                                                          String normalizedName,
                                                          Long batchId,
                                                          String owner,
                                                          int limit) {
        return listCurrentRuleIncludeRecords(ruleCode, normalizedName, batchId, owner, limit);
    }

    /**
     * 查询当前规则下已经纳入统计的历史样本。
     *
     * <p>用于 recheck_rule_records 第一阶段：只检查当前规则下 include 记录是否命中当前规则排除词，
     * 命中后从当前规则解绑回 legacy_fallback。</p>
     *
     * @param ruleCode       归一化规则编码，不允许为空
     * @param normalizedName 当前规则归一化商品名称，不允许为空
     * @param batchId        可选导入批次 ID；为空时不按批次筛选
     * @param owner          可选归属人；为空时不按归属人筛选
     * @param limit          最大返回记录数，调用方已限制上限
     * @return 当前规则下的 include 候选购买记录
     */
    public List<PurchaseRecord> listCurrentRuleIncludeRecords(String ruleCode,
                                                              String normalizedName,
                                                              Long batchId,
                                                              String owner,
                                                              int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT * FROM purchase_records
                WHERE decision = 'include'
                  AND (
                        normalization_rule = ?
                        OR normalized_name = ?
                  )
                """);
        List<Object> args = new ArrayList<>();
        args.add(ruleCode);
        args.add(normalizedName);
        if (batchId != null) {
            sql.append(" AND batch_id = ?");
            args.add(batchId);
        }
        if (owner != null && !owner.isBlank()) {
            sql.append(" AND owner = ?");
            args.add(owner.trim());
        }
        sql.append(" ORDER BY order_time DESC, id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), rowMapper(), args.toArray());
    }

    /**
     * 查询历史样本重算时可重新匹配规则的 include 记录。
     *
     * <p>用于 recheck_rule_records 第二阶段：不限制 legacy_fallback，以便当前规则可以重新认领
     * 已被错误归一化到其他规则但完整规则匹配结果属于当前规则的记录。</p>
     *
     * @param batchId 可选导入批次 ID；为空时不按批次筛选
     * @param owner   可选归属人；为空时不按归属人筛选
     * @param limit   最大返回记录数，调用方已限制上限
     * @return 可重新匹配规则的 include 候选购买记录
     */
    public List<PurchaseRecord> listIncludeRecordsForRuleRecheck(Long batchId, String owner, int limit) {
        StringBuilder sql = new StringBuilder("""
                SELECT * FROM purchase_records
                WHERE decision = 'include'
                """);
        List<Object> args = new ArrayList<>();
        if (batchId != null) {
            sql.append(" AND batch_id = ?");
            args.add(batchId);
        }
        if (owner != null && !owner.isBlank()) {
            sql.append(" AND owner = ?");
            args.add(owner.trim());
        }
        sql.append(" ORDER BY order_time DESC, id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), rowMapper(), args.toArray());
    }

    /**
     * 查询指定商品的历史有效单价样本。
     *
     * <p>默认只返回正式统计口径内的记录：
     * decision = include，is_duplicate = 0，dedupe_status = unique。</p>
     *
     * @param normalizedName 归一化商品名称
     * @return 历史单位价格列表
     */
    public List<Double> listUnitPrices(String normalizedName) {
        return jdbcTemplate.queryForList("""
                SELECT unit_price FROM purchase_records
                WHERE normalized_name = ?
                  AND decision = 'include'
                  AND is_duplicate = 0
                  AND dedupe_status = 'unique'
                  AND unit_price IS NOT NULL
                  AND total_amount > 0
                """, Double.class, normalizedName);
    }

    /**
     * 查询指定商品的历史有效价格记录。
     *
     * <p>默认只返回正式统计口径内的记录：
     * decision = include，is_duplicate = 0，dedupe_status = unique。</p>
     *
     * @param normalizedName 归一化商品名称
     * @return 历史有效价格记录列表
     */
    public List<PurchaseRecord> listPriceHistoryRecords(String normalizedName) {
        return jdbcTemplate.query("""
                SELECT * FROM purchase_records
                WHERE normalized_name = ?
                  AND decision = 'include'
                  AND is_duplicate = 0
                  AND dedupe_status = 'unique'
                  AND unit_price IS NOT NULL
                  AND total_amount > 0
                  AND COALESCE(NULLIF(UPPER(TRIM(currency)), ''), 'CNY') = 'CNY'
                ORDER BY order_time
                """, rowMapper(), normalizedName);
    }

    /**
     * 按关键词检索原始购买记录样本。
     *
     * <p>该查询覆盖 product_name、sku、category、sub_category 和 normalized_name，
     * 只用于原始订单样本检索，不要求记录已纳入价格基线统计。</p>
     *
     * @param keyword       查询关键词，已由应用服务 trim
     * @param owner         可选订单归属人；为空时查询全家庭样本
     * @param fromOrderTime 可选订单时间下界，格式 yyyy-MM-dd HH:mm:ss
     * @param toOrderTime   可选订单时间上界，格式 yyyy-MM-dd HH:mm:ss
     * @param limit         最大返回条数
     * @param productKeyword 可选第二个关键词，匹配商品原名、归一化名称和分类
     * @return 按订单时间倒序排列的原始购买记录样本
     */
    public List<PurchaseRecord> listByKeyword(String keyword,
                                              String owner,
                                              String fromOrderTime,
                                              String toOrderTime,
                                              int limit,
                                              String productKeyword) {
        String likeKeyword = "%" + escapeLikeKeyword(keyword) + "%";
        String productFilter = productKeyword == null ? null : "%" + escapeLikeKeyword(productKeyword) + "%";
        return jdbcTemplate.query("""
                SELECT * FROM purchase_records
                WHERE (? IS NULL OR owner = ?)
                  AND (? IS NULL OR order_time >= ?)
                  AND (? IS NULL OR order_time <= ?)
                  AND (
                    COALESCE(product_name, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(sku, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(category, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(sub_category, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(normalized_name, '') LIKE ? ESCAPE '\\'
                  )
                  AND (? IS NULL
                    OR COALESCE(product_name, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(normalized_name, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(category, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(sub_category, '') LIKE ? ESCAPE '\\')
                ORDER BY order_time DESC, id DESC
                LIMIT ?
                """, rowMapper(),
                owner, owner,
                fromOrderTime, fromOrderTime,
                toOrderTime, toOrderTime,
                likeKeyword, likeKeyword, likeKeyword, likeKeyword, likeKeyword,
                productFilter, productFilter, productFilter, productFilter, productFilter,
                limit);
    }

    /**
     * 统计按关键词命中的原始购买记录数量。
     *
     * <p>该数量不受 limit 影响，用于响应 matchedCount，帮助 LLM 区分总命中数和实际返回数。</p>
     *
     * @param keyword       查询关键词，已由应用服务 trim
     * @param owner         可选订单归属人；为空时查询全家庭样本
     * @param fromOrderTime 可选订单时间下界，格式 yyyy-MM-dd HH:mm:ss
     * @param toOrderTime   可选订单时间上界，格式 yyyy-MM-dd HH:mm:ss
     * @param productKeyword 可选第二个关键词，与明细查询使用相同筛选条件
     * @return 符合条件的原始购买记录数量
     */
    public int countByKeyword(String keyword, String owner, String fromOrderTime, String toOrderTime, String productKeyword) {
        String likeKeyword = "%" + escapeLikeKeyword(keyword) + "%";
        String productFilter = productKeyword == null ? null : "%" + escapeLikeKeyword(productKeyword) + "%";
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM purchase_records
                WHERE (? IS NULL OR owner = ?)
                  AND (? IS NULL OR order_time >= ?)
                  AND (? IS NULL OR order_time <= ?)
                  AND (
                    COALESCE(product_name, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(sku, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(category, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(sub_category, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(normalized_name, '') LIKE ? ESCAPE '\\'
                  )
                  AND (? IS NULL
                    OR COALESCE(product_name, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(normalized_name, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(category, '') LIKE ? ESCAPE '\\'
                    OR COALESCE(sub_category, '') LIKE ? ESCAPE '\\')
                """, Integer.class,
                owner, owner,
                fromOrderTime, fromOrderTime,
                toOrderTime, toOrderTime,
                likeKeyword, likeKeyword, likeKeyword, likeKeyword, likeKeyword,
                productFilter, productFilter, productFilter, productFilter, productFilter);
        return count == null ? 0 : count;
    }

    /**
     * 转义 SQL LIKE 通配符，避免用户输入 % 或 _ 导致扩大匹配范围。
     *
     * @param keyword 已 trim 的查询关键词
     * @return 可安全用于 LIKE 的关键词片段
     */
    private String escapeLikeKeyword(String keyword) {
        return keyword
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    /**
     * 追加商品名和 SKU 的关键词过滤条件。
     *
     * @param sql             正在构建的 SQL
     * @param args            SQL 参数列表
     * @param keywords        关键词列表，允许为空
     * @param excludedKeyword true 表示排除命中关键词的商品，false 表示只保留命中关键词的商品
     */
    private void appendKeywordFilter(StringBuilder sql,
                                     List<Object> args,
                                     List<String> keywords,
                                     boolean excludedKeyword) {
        List<String> safeKeywords = keywords == null ? List.of() : keywords.stream()
                .filter(keyword -> keyword != null && !keyword.isBlank())
                .map(String::trim)
                .toList();
        if (safeKeywords.isEmpty()) {
            return;
        }
        sql.append(excludedKeyword ? " AND NOT (" : " AND (");
        for (int index = 0; index < safeKeywords.size(); index++) {
            if (index > 0) {
                sql.append(" OR ");
            }
            sql.append("(COALESCE(product_name, '') LIKE ? ESCAPE '\\' OR COALESCE(sku, '') LIKE ? ESCAPE '\\')");
            String likeKeyword = "%" + escapeLikeKeyword(safeKeywords.get(index)) + "%";
            args.add(likeKeyword);
            args.add(likeKeyword);
        }
        sql.append(")");
    }

    /**
     * 查询指定归一化商品和单位的有效历史单价区间。
     *
     * <p>用于手动录入时拦截明显偏离历史区间的自然语言抽取结果。</p>
     *
     * @param normalizedName 归一化商品名称
     * @param unit           标准单位
     * @return 历史样本数量、最低价和最高价
     */
    public PriceRangeStats priceRangeStats(String normalizedName, String unit) {
        return jdbcTemplate.queryForObject("""
                SELECT COUNT(*) AS sample_size,
                       MIN(unit_price) AS historical_min,
                       MAX(unit_price) AS historical_max
                FROM purchase_records
                WHERE normalized_name = ?
                  AND unit = ?
                  AND decision = 'include'
                  AND is_duplicate = 0
                  AND dedupe_status = 'unique'
                  AND unit_price IS NOT NULL
                  AND total_amount > 0
                """, (rs, rowNum) -> new PriceRangeStats(
                rs.getInt("sample_size"),
                nullableDouble(rs, "historical_min"),
                nullableDouble(rs, "historical_max")
        ), normalizedName, unit);
    }

    /**
     * 更新购买记录的统计决策。
     *
     * @param id       购买记录 ID
     * @param decision 统计决策，通常为 include 或 exclude
     * @return 更新记录数
     */
    public int updateDecision(long id, String decision) {
        return jdbcTemplate.update("UPDATE purchase_records SET decision = ? WHERE id = ?", decision, id);
    }

    /**
     * 更新购买记录的归一化商品名和统计决策。
     *
     * @param id             购买记录 ID
     * @param normalizedName 归一化商品名
     * @param decision       统计决策
     * @return 更新记录数
     */
    public int updateNormalizationAndDecision(long id, String normalizedName, String decision) {
        return jdbcTemplate.update("""
                UPDATE purchase_records
                SET normalized_name = ?, decision = ?
                WHERE id = ?
                """, normalizedName, decision, id);
    }

    /**
     * 根据指定归一化规则回填购买记录统计字段。
     *
     * <p>该方法只更新归一化名称、标准数量、单位、单价、统计决策和命中规则；
     * 不修改商品标题、SKU、平台、归属人、订单时间、来源和备注等原始溯源字段。</p>
     *
     * @param id                购买记录 ID
     * @param normalizedName    规则对应的归一化商品名称
     * @param quantity          解析后的标准数量
     * @param unit              规则标准单位
     * @param unitPrice         重新计算后的标准单价
     * @param decision          统计决策，自动回填时为 include
     * @param normalizationRule 命中的规则编码
     * @return 更新记录数
     */
    public int updateNormalizedRecordAfterRuleApply(long id,
                                                    String normalizedName,
                                                    double quantity,
                                                    String unit,
                                                    double unitPrice,
                                                    String decision,
                                                    String normalizationRule) {
        return jdbcTemplate.update("""
                UPDATE purchase_records
                SET normalized_name = ?,
                    quantity = ?,
                    unit = ?,
                    unit_price = ?,
                    decision = ?,
                    normalization_rule = ?
                WHERE id = ?
                """, normalizedName, quantity, unit, unitPrice, decision, normalizationRule, id);
    }

    /**
     * 历史样本重算后从当前规则解绑购买记录。
     *
     * <p>该方法只更新 normalized_name、normalization_rule 和 decision；
     * 用于把命中当前规则排除词的 include 记录恢复为 legacy_fallback，等待后续规则重新匹配。</p>
     *
     * @param id                购买记录 ID
     * @param normalizedName    解绑后的归一化名称，通常恢复为原始 product_name
     * @param normalizationRule 解绑后的规则标识，当前为 legacy_fallback
     * @param decision          统计决策，当前保持 include
     * @return 更新记录数
     */
    public int resetNormalizationAfterRuleRecheck(long id,
                                                  String normalizedName,
                                                  String normalizationRule,
                                                  String decision) {
        return jdbcTemplate.update("""
                UPDATE purchase_records
                SET normalized_name = ?,
                    normalization_rule = ?,
                    decision = ?
                WHERE id = ?
                """, normalizedName, normalizationRule, decision, id);
    }

    /**
     * 历史样本重算后更新购买记录的归一化规则归属。
     *
     * <p>仅当记录现有单位已经与目标规则标准单位一致时使用；
     * 不修改数量、单位、金额和单价，避免单位不一致时污染价格基准线。</p>
     *
     * @param id                购买记录 ID
     * @param normalizedName    当前规则归一化商品名称
     * @param normalizationRule 当前规则编码
     * @return 更新记录数
     */
    public int updateNormalizationRuleAfterRecheck(long id, String normalizedName, String normalizationRule) {
        return jdbcTemplate.update("""
                UPDATE purchase_records
                SET normalized_name = ?,
                    normalization_rule = ?,
                    decision = 'include'
                WHERE id = ?
                """, normalizedName, normalizationRule, id);
    }

    /**
     * 更新购买记录的统计决策和去重状态。
     *
     * <p>用于处理疑似重复订单的人工复核结果：确认纳入时恢复为 unique，
     * 确认排除时保持 duplicate。</p>
     *
     * @param id           购买记录 ID
     * @param decision     统计决策
     * @param duplicate    是否为重复订单
     * @param dedupeStatus 去重状态
     * @return 更新记录数
     */
    public int updateDecisionAndDedupe(long id, String decision, boolean duplicate, String dedupeStatus) {
        return jdbcTemplate.update("""
                UPDATE purchase_records
                SET decision = ?, is_duplicate = ?, dedupe_status = ?
                WHERE id = ?
                """, decision, duplicate ? 1 : 0, dedupeStatus, id);
    }

    /**
     * 查询指定月份内纳入正式统计的购买记录。
     *
     * <p>默认只返回 decision = include、is_duplicate = 0、dedupe_status = unique，
     * 且统计金额大于 0 的记录。</p>
     *
     * @param month 月份，格式为 yyyy-MM
     * @return 月度有效购买记录列表
     */
    public List<PurchaseRecord> listIncludedByMonth(String month) {
        return jdbcTemplate.query("""
                SELECT * FROM purchase_records
                WHERE substr(order_time, 1, 7) = ?
                  AND decision = 'include'
                  AND is_duplicate = 0
                  AND dedupe_status = 'unique'
                  AND total_amount > 0
                ORDER BY order_time
                """, rowMapper(), month);
    }

    private RowMapper<PurchaseRecord> rowMapper() {
        return (rs, rowNum) -> new PurchaseRecord(
                rs.getLong("id"), rs.getLong("batch_id"), rs.getString("order_time"),
                rs.getString("platform"), rs.getString("owner"), rs.getString("product_name"),
                rs.getString("normalized_name"), rs.getString("sku"), rs.getString("category"),
                rs.getString("sub_category"), nullableDouble(rs, "quantity"), rs.getString("unit"),
                nullableDouble(rs, "total_amount"), nullableDouble(rs, "product_amount"),
                nullableDouble(rs, "paid_amount"), nullableDouble(rs, "shipping_fee"),
                rs.getString("amount_source"), nullableDouble(rs, "unit_price"), rs.getString("currency"),
                rs.getString("decision"), rs.getInt("is_duplicate") == 1, rs.getString("dedupe_status"),
                rs.getString("source_file"), rs.getString("shop_name"), rs.getString("note"),
                rs.getString("source_text"), safeColumn(rs, "normalization_rule"), rs.getString("created_at")
        );
    }

    private String safeColumn(ResultSet rs, String columnName) {
        try {
            return rs.getString(columnName);
        } catch (SQLException e) {
            return null;
        }
    }

    private Double nullableDouble(ResultSet rs, String columnName) throws SQLException {
        double value = rs.getDouble(columnName);
        return rs.wasNull() ? null : value;
    }

    public record PriceRangeStats(int sampleSize, Double historicalMin, Double historicalMax) {
    }
}
