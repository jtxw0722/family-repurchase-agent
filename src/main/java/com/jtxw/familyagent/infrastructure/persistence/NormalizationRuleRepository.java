package com.jtxw.familyagent.infrastructure.persistence;

import com.jtxw.familyagent.common.ClockUtils;
import com.jtxw.familyagent.domain.model.NormalizationLibraryItem;
import com.jtxw.familyagent.domain.model.PriceOverviewItem;
import com.jtxw.familyagent.domain.policy.ProductRule;
import com.jtxw.familyagent.domain.policy.UnitFamily;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * @Author: jtxw
 * @Date: 2026/11/19 19:39:30
 * @Description: 归一化规则仓储，负责读取和维护 SQLite 商品规则、关键词及有效历史样本统计
 */
@Repository
public class NormalizationRuleRepository {
    /**
     * 正向匹配关键词类型，命中后当前规则可作为候选。
     */
    private static final String MATCH_TYPE_INCLUDE = "include";
    /**
     * 负向排除关键词类型，命中后仅排除当前规则。
     */
    private static final String MATCH_TYPE_EXCLUDE = "exclude";

    /** 规则库价格统计的有效样本过滤条件，查询中购买记录的别名固定为 p。 */
    private static final String EFFECTIVE_PRICE_SAMPLE = """
            p.decision = 'include'
            AND p.is_duplicate = 0
            AND p.dedupe_status = 'unique'
            AND p.unit_price IS NOT NULL
            AND p.total_amount > 0
            """;

    /** 偶数样本的两个中间单价使用算术平均，除数固定为二。 */
    private static final BigDecimal MEDIAN_DIVISOR = BigDecimal.valueOf(2);

    /**
     * SQLite 访问模板，用于读取归一化规则和动态样本统计。
     */
    private final JdbcTemplate jdbcTemplate;

    /**
     * 创建归一化规则仓储。
     * @param jdbcTemplate SQLite 访问模板，不允许为空
     */
    public NormalizationRuleRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 查询启用的商品归一化规则，并组装为领域匹配器使用的 ProductRule。
     *
     * @return 按 priority 降序排列的启用规则列表
     */
    public List<ProductRule> listEnabledProductRules() {
        return jdbcTemplate.query("""
                SELECT id, rule_code, normalized_name, category, standard_unit, unit_family, priority
                FROM normalization_rules
                WHERE enabled = 1
                ORDER BY priority DESC, id ASC
                """, (rs, rowNum) -> new ProductRule(
                rs.getString("rule_code"),
                rs.getString("normalized_name"),
                rs.getString("category"),
                rs.getInt("priority"),
                listEnabledKeywords(rs.getLong("id"), MATCH_TYPE_INCLUDE),
                listEnabledKeywords(rs.getLong("id"), MATCH_TYPE_EXCLUDE),
                rs.getString("standard_unit"),
                unitFamily(rs.getString("unit_family"))
        ));
    }

    /**
     * 查询归一化名称库展示数据。
     *
     * <p>sampleCount 使用现有价格基准线仓储的有效历史样本口径：
     * decision = include、非重复、dedupe_status = unique、unit_price 有效且 total_amount 大于 0。
     * 单价中位数还要求历史单位与当前标准单位相同，避免混算不同计量单位。</p>
     *
     * @return 按展示顺序排列的名称库条目
     */
    public List<NormalizationLibraryItem> listLibraryItems() {
        return jdbcTemplate.query("""
                SELECT id, rule_code, normalized_name, category, standard_unit, unit_family,
                       priority, enabled, source
                FROM normalization_rules
                ORDER BY display_order IS NULL, display_order, id
                """, (rs, rowNum) -> {
            long ruleId = rs.getLong("id");
            String normalizedName = rs.getString("normalized_name");
            return new NormalizationLibraryItem(
                    rs.getString("rule_code"),
                    normalizedName,
                    rs.getString("category"),
                    rs.getString("standard_unit"),
                    rs.getString("unit_family"),
                    listEnabledKeywords(ruleId, MATCH_TYPE_INCLUDE),
                    listEnabledKeywords(ruleId, MATCH_TYPE_EXCLUDE),
                    countEffectiveSamples(normalizedName),
                    rs.getInt("priority"),
                    rs.getInt("enabled") == 1,
                    rs.getString("source"),
                    medianEffectiveUnitPrice(normalizedName, rs.getString("standard_unit"))
            );
        });
    }

    public List<String> listRuleCodesInDisplayOrder() {
        return jdbcTemplate.queryForList("""
                SELECT rule_code FROM normalization_rules
                ORDER BY display_order IS NULL, display_order, id
                """, String.class);
    }

    public void updateDisplayOrder(List<String> ruleCodes) {
        for (int index = 0; index < ruleCodes.size(); index++) {
            int updated = jdbcTemplate.update(
                    "UPDATE normalization_rules SET display_order = ? WHERE rule_code = ?",
                    index + 1, ruleCodes.get(index));
            if (updated != 1) {
                throw new IllegalStateException("规则列表已变化，请取消排序并刷新列表后重试。");
            }
        }
    }

    /**
     * 批量查询所有规则的首页单价摘要，避免对每个商品单独查询三项价格。
     *
     * @return 每个归一化商品一条结果，无可比样本时保留商品行
     */
    public List<PriceOverviewItem> listPriceOverview() {
        // 以规则标准单位筛选可比样本，时间相同以较新的入库主键判定最近一笔。
        return jdbcTemplate.query("""
                WITH ranked_prices AS (
                    SELECT r.id AS rule_id, p.unit_price, datetime(p.order_time) AS purchase_time,
                           ROW_NUMBER() OVER (PARTITION BY r.id ORDER BY p.unit_price) AS price_rank,
                           COUNT(*) OVER (PARTITION BY r.id) AS sample_count,
                           ROW_NUMBER() OVER (PARTITION BY r.id ORDER BY datetime(p.order_time) DESC, p.id DESC) AS recent_rank
                    FROM normalization_rules r
                    JOIN purchase_records p ON p.normalized_name = r.normalized_name
                    WHERE %s
                      AND LOWER(TRIM(p.unit)) = NULLIF(LOWER(TRIM(r.standard_unit)), '')
                      AND COALESCE(NULLIF(UPPER(TRIM(p.currency)), ''), 'CNY') = 'CNY'
                )
                SELECT r.normalized_name, r.category, r.standard_unit,
                       COALESCE(MAX(p.sample_count), 0) AS sample_count,
                       MIN(p.unit_price) AS minimum_price,
                       MAX(CASE WHEN p.price_rank = (p.sample_count + 1) / 2 THEN p.unit_price END) AS lower_middle,
                       MAX(CASE WHEN p.price_rank = (p.sample_count + 2) / 2 THEN p.unit_price END) AS upper_middle,
                       MAX(CASE WHEN p.recent_rank = 1 AND p.purchase_time IS NOT NULL THEN p.unit_price END) AS latest_price,
                       MAX(CASE WHEN p.recent_rank = 1 THEN date(p.purchase_time) END) AS latest_date
                FROM normalization_rules r LEFT JOIN ranked_prices p ON p.rule_id = r.id
                GROUP BY r.id
                ORDER BY r.display_order IS NULL, r.display_order, r.id
                """.formatted(EFFECTIVE_PRICE_SAMPLE), (rs, rowNum) -> {
            // 在 Java 中用十进制数求中位，避免 SQL 浮点平均产生尾差。
            BigDecimal lower = rs.getBigDecimal("lower_middle");
            BigDecimal median = lower == null ? null
                    : lower.add(rs.getBigDecimal("upper_middle")).divide(MEDIAN_DIVISOR);
            return new PriceOverviewItem(rs.getString("normalized_name"), rs.getString("category"),
                    rs.getString("standard_unit"), rs.getBigDecimal("minimum_price"), median,
                    rs.getBigDecimal("latest_price"), rs.getString("latest_date"), rs.getInt("sample_count"));
        });
    }

    /**
     * 根据规则编码查询规则主表记录。
     *
     * @param ruleCode 规则业务编码，不允许为空
     * @return 规则记录；不存在时返回空
     */
    public Optional<NormalizationRuleRow> findRuleByCode(String ruleCode) {
        List<NormalizationRuleRow> rows = jdbcTemplate.query("""
                SELECT id, rule_code, normalized_name, category, standard_unit, unit_family,
                       priority, enabled, source
                FROM normalization_rules
                WHERE rule_code = ?
                """, (rs, rowNum) -> new NormalizationRuleRow(
                rs.getLong("id"),
                rs.getString("rule_code"),
                rs.getString("normalized_name"),
                rs.getString("category"),
                rs.getString("standard_unit"),
                rs.getString("unit_family"),
                rs.getInt("priority"),
                rs.getInt("enabled") == 1,
                rs.getString("source")
        ), ruleCode);
        return rows.stream().findFirst();
    }

    /**
     * 判断规则编码是否已经存在。
     *
     * @param ruleCode 规则业务编码
     * @return 存在返回 true
     */
    public boolean existsRuleCode(String ruleCode) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM normalization_rules
                WHERE rule_code = ?
                """, Integer.class, ruleCode);
        return count != null && count > 0;
    }

    /**
     * 判断归一化名称是否已经被其他规则占用。
     *
     * @param normalizedName 归一化商品名称
     * @param excludedRuleId 需要排除的当前规则 ID；新增规则时传 null
     * @return 已被占用返回 true
     */
    public boolean existsNormalizedName(String normalizedName, Long excludedRuleId) {
        Integer count;
        if (excludedRuleId == null) {
            count = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM normalization_rules
                    WHERE normalized_name = ?
                    """, Integer.class, normalizedName);
        } else {
            count = jdbcTemplate.queryForObject("""
                    SELECT COUNT(*) FROM normalization_rules
                    WHERE normalized_name = ?
                      AND id <> ?
                    """, Integer.class, normalizedName, excludedRuleId);
        }
        return count != null && count > 0;
    }

    /**
     * 插入一条启用的归一化规则。
     *
     * @param ruleCode       规则业务编码
     * @param normalizedName 归一化商品名称
     * @param category       商品品类
     * @param standardUnit   标准统计单位
     * @param unitFamily     单位族数据库文本
     * @param priority       规则优先级
     * @param source         数据来源
     * @return 新增规则的数据库 ID
     */
    public long createRule(String ruleCode,
                           String normalizedName,
                           String category,
                           String standardUnit,
                           String unitFamily,
                           int priority,
                           String source) {
        String now = ClockUtils.nowText();
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement preparedStatement = connection.prepareStatement("""
                    INSERT INTO normalization_rules(rule_code, normalized_name, category, standard_unit, unit_family,
                        priority, enabled, source, created_at, updated_at, display_order)
                    VALUES (?, ?, ?, ?, ?, ?, 1, ?, ?, ?,
                        (SELECT COALESCE(MAX(display_order), 0) + 1 FROM normalization_rules))
                    """, Statement.RETURN_GENERATED_KEYS);
            preparedStatement.setString(1, ruleCode);
            preparedStatement.setString(2, normalizedName);
            preparedStatement.setString(3, category);
            preparedStatement.setString(4, standardUnit);
            preparedStatement.setString(5, unitFamily);
            preparedStatement.setInt(6, priority);
            preparedStatement.setString(7, source);
            preparedStatement.setString(8, now);
            preparedStatement.setString(9, now);
            return preparedStatement;
        }, keyHolder);
        Number id = keyHolder.getKey();
        if (id == null) {
            throw new IllegalStateException("归一化规则新增失败，未能获取规则 ID");
        }
        return id.longValue();
    }

    /**
     * 更新规则主表基础字段，不修改关键词。
     *
     * @param ruleId         规则数据库 ID
     * @param normalizedName 归一化商品名称
     * @param category       商品品类
     * @param standardUnit   标准统计单位
     * @param unitFamily     单位族数据库文本
     * @param priority       规则优先级
     * @param enabled        是否启用
     */
    public void updateRule(long ruleId,
                           String normalizedName,
                           String category,
                           String standardUnit,
                           String unitFamily,
                           int priority,
                           boolean enabled) {
        jdbcTemplate.update("""
                UPDATE normalization_rules
                SET normalized_name = ?,
                    category = ?,
                    standard_unit = ?,
                    unit_family = ?,
                    priority = ?,
                    enabled = ?,
                    updated_at = ?
                WHERE id = ?
                """, normalizedName, category, standardUnit, unitFamily, priority, enabled ? 1 : 0,
                ClockUtils.nowText(), ruleId);
    }

    /**
     * 软禁用规则主表记录。
     *
     * @param ruleId 规则数据库 ID
     */
    public void disableRule(long ruleId) {
        jdbcTemplate.update("""
                UPDATE normalization_rules
                SET enabled = 0,
                    updated_at = ?
                WHERE id = ?
                """, ClockUtils.nowText(), ruleId);
    }

    /**
     * 查询指定关键词记录。
     *
     * @param ruleId    规则数据库 ID
     * @param keyword   关键词文本
     * @param matchType 关键词类型
     * @return 关键词记录；不存在时返回空
     */
    public Optional<NormalizationRuleKeywordRow> findKeyword(long ruleId, String keyword, String matchType) {
        List<NormalizationRuleKeywordRow> rows = jdbcTemplate.query("""
                SELECT id, rule_id, keyword, match_type, priority, enabled, source
                FROM normalization_rule_keywords
                WHERE rule_id = ?
                  AND keyword = ?
                  AND match_type = ?
                """, (rs, rowNum) -> new NormalizationRuleKeywordRow(
                rs.getLong("id"),
                rs.getLong("rule_id"),
                rs.getString("keyword"),
                rs.getString("match_type"),
                rs.getInt("priority"),
                rs.getInt("enabled") == 1,
                rs.getString("source")
        ), ruleId, keyword, matchType);
        return rows.stream().findFirst();
    }

    /**
     * 查询指定规则和匹配类型下的全部关键词记录，包含已禁用记录。
     *
     * @param ruleId    规则数据库 ID
     * @param matchType 关键词类型，include 或 exclude
     * @return 关键词记录列表，按主键升序排列
     */
    public List<NormalizationRuleKeywordRow> listKeywords(long ruleId, String matchType) {
        return jdbcTemplate.query("""
                SELECT id, rule_id, keyword, match_type, priority, enabled, source
                FROM normalization_rule_keywords
                WHERE rule_id = ?
                  AND match_type = ?
                ORDER BY id ASC
                """, (rs, rowNum) -> new NormalizationRuleKeywordRow(
                rs.getLong("id"),
                rs.getLong("rule_id"),
                rs.getString("keyword"),
                rs.getString("match_type"),
                rs.getInt("priority"),
                rs.getInt("enabled") == 1,
                rs.getString("source")
        ), ruleId, matchType);
    }

    /**
     * 判断同一规则下同一关键词是否存在启用的相反语义。
     *
     * @param ruleId    规则数据库 ID
     * @param keyword   关键词文本
     * @param matchType 当前准备写入的关键词类型
     * @return 存在启用冲突返回 true
     */
    public boolean existsEnabledKeywordWithOtherMatchType(long ruleId, String keyword, String matchType) {
        String otherMatchType = MATCH_TYPE_INCLUDE.equals(matchType) ? MATCH_TYPE_EXCLUDE : MATCH_TYPE_INCLUDE;
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM normalization_rule_keywords
                WHERE rule_id = ?
                  AND keyword = ?
                  AND match_type = ?
                  AND enabled = 1
                """, Integer.class, ruleId, keyword, otherMatchType);
        return count != null && count > 0;
    }

    /**
     * 插入新的关键词记录。
     *
     * @param ruleId    规则数据库 ID
     * @param keyword   关键词文本
     * @param matchType 关键词类型
     * @param priority  关键词优先级
     * @param source    数据来源
     */
    public void insertKeyword(long ruleId, String keyword, String matchType, int priority, String source) {
        String now = ClockUtils.nowText();
        jdbcTemplate.update("""
                INSERT INTO normalization_rule_keywords(rule_id, keyword, match_type, priority, enabled,
                    source, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, ?, ?, ?)
                """, ruleId, keyword, matchType, priority, source, now, now);
    }

    /**
     * 按快照同步指定类型的关键词。
     *
     * <p>目标列表中的关键词会被插入或重新启用；目标列表外的同类型旧关键词会被软禁用。
     * 该方法不处理 include / exclude 之间的业务冲突，调用方应先完成校验。</p>
     *
     * @param ruleId         规则数据库 ID
     * @param matchType      关键词类型，include 或 exclude
     * @param targetKeywords 目标关键词快照，已由应用层完成 trim 和去重
     * @param priority       新增或重新启用关键词使用的优先级
     * @param source         新增或重新启用关键词的数据来源
     */
    public void syncKeywords(long ruleId,
                             String matchType,
                             List<String> targetKeywords,
                             int priority,
                             String source) {
        List<NormalizationRuleKeywordRow> existingKeywords = listKeywords(ruleId, matchType);
        for (NormalizationRuleKeywordRow existingKeyword : existingKeywords) {
            if (!targetKeywords.contains(existingKeyword.keyword()) && existingKeyword.enabled()) {
                disableKeyword(existingKeyword.id());
            }
        }
        for (String targetKeyword : targetKeywords) {
            Optional<NormalizationRuleKeywordRow> existingKeyword = existingKeywords.stream()
                    .filter(keyword -> targetKeyword.equals(keyword.keyword()))
                    .findFirst();
            if (existingKeyword.isPresent()) {
                if (!existingKeyword.get().enabled()) {
                    enableKeyword(existingKeyword.get().id(), priority, source);
                }
            } else {
                insertKeyword(ruleId, targetKeyword, matchType, priority, source);
            }
        }
    }

    /**
     * 恢复启用已存在的关键词记录，并更新优先级和来源。
     *
     * @param keywordId 关键词数据库 ID
     * @param priority  关键词优先级
     * @param source    数据来源
     */
    public void enableKeyword(long keywordId, int priority, String source) {
        jdbcTemplate.update("""
                UPDATE normalization_rule_keywords
                SET enabled = 1,
                    priority = ?,
                    source = ?,
                    updated_at = ?
                WHERE id = ?
                """, priority, source, ClockUtils.nowText(), keywordId);
    }

    /**
     * 软禁用指定关键词记录。
     *
     * @param keywordId 关键词数据库 ID
     */
    public void disableKeyword(long keywordId) {
        jdbcTemplate.update("""
                UPDATE normalization_rule_keywords
                SET enabled = 0,
                    updated_at = ?
                WHERE id = ?
                """, ClockUtils.nowText(), keywordId);
    }

    /**
     * 查询指定规则下启用的关键词。
     *
     * @param ruleId    归一化规则数据库 ID
     * @param matchType 关键词类型，只允许 include 或 exclude
     * @return 关键词列表；无关键词时返回空集合
     */
    private List<String> listEnabledKeywords(long ruleId, String matchType) {
        return jdbcTemplate.queryForList("""
                SELECT keyword FROM normalization_rule_keywords
                WHERE rule_id = ?
                  AND match_type = ?
                  AND enabled = 1
                ORDER BY priority DESC, id ASC
                """, String.class, ruleId, matchType);
    }

    /**
     * 统计指定归一化名称的有效历史样本数量。
     *
     * @param normalizedName 归一化商品名称
     * @return 与价格基准线仓储一致口径下的历史样本数
     */
    private int countEffectiveSamples(String normalizedName) {
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM purchase_records p
                WHERE normalized_name = ? AND %s
                """.formatted(EFFECTIVE_PRICE_SAMPLE), Integer.class, normalizedName);
        return count == null ? 0 : count;
    }

    /**
     * 查询当前标准单位下的历史单价中位数，不写入数据库。
     *
     * @param normalizedName 归一化商品名称
     * @param standardUnit 当前标准单位，大小写和首尾空白不影响匹配
     * @return 单价中位数，单位为元/标准单位；无匹配样本或未配置标准单位时返回 null
     */
    private BigDecimal medianEffectiveUnitPrice(String normalizedName, String standardUnit) {
        if (standardUnit == null || standardUnit.isBlank()) {
            return null;
        }
        // 奇数个样本取中间值，偶数个取中间两项；仅返回最多两项，避免载入全部历史记录。
        List<BigDecimal> middlePrices = jdbcTemplate.query("""
                WITH ranked_prices AS (
                    SELECT unit_price,
                           ROW_NUMBER() OVER (ORDER BY unit_price) AS price_rank,
                           COUNT(*) OVER () AS sample_count
                    FROM purchase_records p
                    WHERE normalized_name = ?
                      AND %s
                      AND LOWER(TRIM(unit)) = LOWER(TRIM(?))
                )
                SELECT unit_price FROM ranked_prices
                WHERE price_rank IN ((sample_count + 1) / 2, (sample_count + 2) / 2)
                """.formatted(EFFECTIVE_PRICE_SAMPLE),
                (rs, rowNum) -> rs.getBigDecimal("unit_price"), normalizedName, standardUnit);
        if (middlePrices.isEmpty()) {
            return null;
        }
        return middlePrices.stream().reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(middlePrices.size()));
    }

    /**
     * 将数据库单位族文本转换为领域枚举。
     *
     * @param value 数据库中的 unit_family 文本
     * @return 领域单位族枚举；无法识别时返回 UNKNOWN
     */
    private UnitFamily unitFamily(String value) {
        if (value == null || value.isBlank()) {
            return UnitFamily.UNKNOWN;
        }
        return UnitFamily.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * 归一化规则主表记录。
     *
     * @param id             规则数据库 ID
     * @param ruleCode       规则业务编码
     * @param normalizedName 归一化商品名称
     * @param category       商品品类
     * @param standardUnit   标准统计单位
     * @param unitFamily     单位族数据库文本
     * @param priority       规则优先级
     * @param enabled        是否启用
     * @param source         数据来源
     */
    public record NormalizationRuleRow(long id,
                                       String ruleCode,
                                       String normalizedName,
                                       String category,
                                       String standardUnit,
                                       String unitFamily,
                                       int priority,
                                       boolean enabled,
                                       String source) {
    }

    /**
     * 归一化规则关键词记录。
     *
     * @param id        关键词数据库 ID
     * @param ruleId    规则数据库 ID
     * @param keyword   关键词文本
     * @param matchType 关键词类型
     * @param priority  关键词优先级
     * @param enabled   是否启用
     * @param source    数据来源
     */
    public record NormalizationRuleKeywordRow(long id,
                                              long ruleId,
                                              String keyword,
                                              String matchType,
                                              int priority,
                                              boolean enabled,
                                              String source) {
    }
}
