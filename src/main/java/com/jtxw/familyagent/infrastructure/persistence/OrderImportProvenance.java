package com.jtxw.familyagent.infrastructure.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jtxw.familyagent.domain.model.ImportResult;
import com.jtxw.familyagent.domain.model.PurchaseRecord;
import com.jtxw.familyagent.domain.model.RawPurchaseRecord;
import com.jtxw.familyagent.domain.model.SourceProductIdentity;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * @Author: jtxw
 * @Date: 2026/12/05 14:04:20
 * @Description: 记录订单来源，为在线导入和文件导入提供统一的查重判断
 */
@Repository
public class OrderImportProvenance {
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private final JdbcTemplate jdbc;
    private final ObjectMapper json = new ObjectMapper();
    private final byte[] fingerprintKey;
    private final byte[] signingKey;

    public OrderImportProvenance(JdbcTemplate jdbc,
            @Value("${family-agent.order-import.hmac-key:}") String configuredKey) {
        this.jdbc = jdbc;
        if (configuredKey.isBlank()) {
            fingerprintKey = null;
            signingKey = new byte[32];
            new SecureRandom().nextBytes(signingKey);
        } else {
            try {
                fingerprintKey = Base64.getDecoder().decode(configuredKey.strip());
                if (fingerprintKey.length < 32) throw new IllegalArgumentException();
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("订单导入 HMAC 密钥必须是至少 32 字节的 Base64 配置");
            }
            signingKey = fingerprintKey;
        }
    }

    public static String fileKey(byte[] digest, String owner, String format) {
        return hash(parts(ENCODER.encodeToString(digest), owner, format));
    }

    public static byte[] digest(byte[] content) {
        return sha256().digest(content);
    }

    public static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A content replay may skip a physical source row. Cross-file skipping requires a unique, explicit sub-order ID. */
    public List<Source> sources(String fileKey, List<RawPurchaseRecord> records) {
        var lines = java.util.stream.IntStream.range(0, records.size())
                .mapToObj(index -> source(fileKey, records.get(index), index + 1)).toList();
        Map<String, Integer> occurrences = new HashMap<>();
        for (Source line : lines) {
            if (line.lineKey() != null) occurrences.merge(line.lineKey(), 1, Integer::sum);
        }
        return lines.stream().map(line -> line.withOccurrences(
                line.lineKey() == null ? 1 : occurrences.get(line.lineKey()))).toList();
    }

    private Source source(String fileKey, RawPurchaseRecord raw, int fallbackRow) {
        var original = raw.importSource();
        if (original == null) {
            return new Source(fileKey, fallbackRow, null, null, null, false, 1,
                    null, null, null, null, raw.quantity(), raw.unit(), raw.sku(), raw.productName(), null);
        }
        String order = fingerprintKey == null || !usableId(original.orderId()) ? null
                : mac(fingerprintKey, parts("order", platform(raw.platform()), raw.owner(), original.orderId()));
        boolean explicit = order != null && usableId(original.subOrderId()) && !original.subOrderId().equals(original.orderId());
        String line = order == null ? null : mac(fingerprintKey, explicit
                ? parts("child", order, original.subOrderId())
                : parts("candidate", order, itemIdentity(original.productLink(), raw.productName()), raw.sku()));
        int row = original.rowNumber() > 0 ? original.rowNumber() : fallbackRow;
        return new Source(fileKey, row, original.orderGroup(), order, line, explicit, 1, original.sourceProductAmount(),
                original.orderPaidAmount(), original.orderShippingFee(), raw.productAmount(), original.purchaseCount(),
                original.purchaseUnit(), raw.sku(), raw.productName(), original.sourceIdentityKey());
    }

    private String itemIdentity(String link, String title) {
        try {
            var uri = java.net.URI.create(link);
            String host = Objects.toString(uri.getHost(), "").toLowerCase(Locale.ROOT);
            if (List.of("item.taobao.com", "detail.tmall.com", "detail.tmall.hk").contains(host)) {
                for (String param : Objects.toString(uri.getRawQuery(), "").split("&")) {
                    if (param.matches("id=[0-9]{1,32}")) return "item:" + param.substring(3);
                }
            }
        } catch (IllegalArgumentException ignored) {
            // Some old exports do not contain a usable item link. Their title can only support review.
        }
        return "title:" + title;
    }

    private boolean usableId(String value) {
        return value != null && value.matches("[A-Za-z0-9_-]{1,128}")
                && value.chars().anyMatch(Character::isDigit) && !value.matches("(?i).*x{2,}.*");
    }

    private String platform(String value) {
        String code = Objects.toString(value, "").strip().toLowerCase(Locale.ROOT);
        return List.of("tmall", "淘宝", "天猫").contains(code) ? "taobao" : code;
    }

    public String sign(PreviewData data) {
        try {
            String payload = ENCODER.encodeToString(json.writeValueAsBytes(data));
            return payload + "." + mac(signingKey, parts("preview", payload));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("无法生成导入预览凭据");
        }
    }

    public PreviewData verify(String token, int rowNumber, String owner) {
        if (token == null || token.isBlank()) return null;
        try {
            int separator = token.indexOf('.');
            if (separator < 1 || token.length() > 16000) throw new IllegalArgumentException();
            String payload = token.substring(0, separator);
            String signature = mac(signingKey, parts("preview", payload));
            if (!MessageDigest.isEqual(signature.getBytes(StandardCharsets.US_ASCII),
                    token.substring(separator + 1).getBytes(StandardCharsets.US_ASCII))) throw new IllegalArgumentException();
            PreviewData data = json.readValue(DECODER.decode(payload), PreviewData.class);
            if (data.source().rowNumber() != rowNumber || !owner.equals(data.owner())) throw new IllegalArgumentException();
            return data;
        } catch (java.io.IOException | IllegalArgumentException e) {
            throw new IllegalArgumentException("第 " + rowNumber + " 行：导入预览凭据失效，请重新预览文件。");
        }
    }

    /** Acquire SQLite's writer lock before any read-then-write duplicate decision in this transaction. */
    public void serializeWrites() {
        jdbc.update("UPDATE order_import_sources SET source_row = source_row WHERE 0");
    }

    public ImportResult completedBatch(String fileKey) {
        return jdbc.query("""
                SELECT b.id, b.total_count FROM order_import_files f
                JOIN raw_import_batches b ON b.id = f.batch_id
                WHERE f.file_key = ? AND b.status = 'completed'
                """, (rs, n) -> new ImportResult(rs.getLong("id"), rs.getInt("total_count"), 0, 0,
                "该文件已导入，本次未新增购买记录或复核项。"), fileKey).stream().findFirst().orElse(null);
    }

    public void completeFile(String fileKey, long batchId) {
        jdbc.update("INSERT INTO order_import_files(file_key, batch_id) VALUES (?, ?)", fileKey, batchId);
    }

    public Match exactOrOrderMatch(Source source) {
        if (source == null) return Match.NEW;
        if (exists("SELECT count(*) FROM order_import_sources WHERE file_key=? AND source_row=?",
                source.fileKey(), source.rowNumber())) return Match.EXACT;
        if (source.reliable() && source.occurrences() > 1) return Match.REVIEW;
        if (source.lineKey() == null) return Match.NEW;
        return jdbc.query("""
                SELECT reliable, occurrences FROM order_import_sources WHERE line_key=? AND file_key<>?
                """, (rs, n) -> rs.getBoolean("reliable") && rs.getInt("occurrences") == 1,
                source.lineKey(), source.fileKey()).stream()
                .reduce((first, next) -> first && next)
                .map(priorReliable -> priorReliable && source.reliable() && source.occurrences() == 1
                        ? Match.EXACT : Match.REVIEW).orElse(Match.NEW);
    }

    /** Business resemblance is only grounds for review. Known distinct orders never match here. */
    public boolean resemblesHistory(Source source, PurchaseRecord record) {
        if (record.orderTime() == null || record.orderTime().length() < 10) return false;
        String identity = source == null ? null : source.sourceIdentityKey();
        String listing = SourceProductIdentity.listing(identity);
        return exists("""
                SELECT count(*) FROM purchase_records p LEFT JOIN order_import_sources s ON s.purchase_id=p.id
                WHERE substr(p.order_time,1,10)=? AND lower(trim(coalesce(p.owner,'')))=lower(trim(?))
                  AND coalesce(p.platform,'')=? AND trim(p.product_name)=? AND trim(coalesce(p.sku,''))=?
                  AND coalesce(p.unit,'')=? AND p.quantity IS ?
                  AND (p.total_amount IS ? OR (p.order_time=? AND s.purchase_count IS ? AND s.source_product_amount IS ?))
                  AND (? IS NULL OR s.file_key IS NULL OR s.file_key<>?)
                  AND (? IS NULL OR s.order_key IS NULL)
                  AND (? IS NULL OR s.source_identity_key IS NULL OR
                       ((s.source_identity_key=? OR s.source_identity_key LIKE ? || ':%') AND
                        (? NOT LIKE '%:sku:%' OR s.source_identity_key NOT LIKE '%:sku:%' OR s.source_identity_key=?)))
                """, record.orderTime().substring(0, 10), record.owner(), platform(record.platform()),
                record.productName().strip(), Objects.toString(record.sku(), "").strip(), record.unit(),
                record.quantity(), record.totalAmount(), record.orderTime(), source == null ? null : source.purchaseCount(),
                source == null ? null : source.sourceProductAmount(), source == null ? null : source.fileKey(),
                source == null ? null : source.fileKey(), source == null ? null : source.orderKey(),
                listing, listing, listing, identity, identity);
    }

    public void save(long purchaseId, Source source, String parsedAmountSource, Double parsedQuantity, String parsedUnit,
                     String sourceOrderTime) {
        if (source == null) return;
        Double specQuantity = null;
        if (source.group() != null && parsedQuantity != null && source.purchaseCount() != null && source.purchaseCount() > 0) {
            specQuantity = parsedQuantity / source.purchaseCount();
        }
        jdbc.update("""
                INSERT INTO order_import_sources(purchase_id,file_key,source_row,source_group,order_key,line_key,reliable,
                    occurrences,source_product_amount,purchase_count,purchase_unit,source_sku,source_product_name,parsed_amount_source,
                    single_spec_quantity,single_spec_unit,source_identity_key,source_order_time)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, purchaseId, source.fileKey(), source.rowNumber(), source.group(), source.orderKey(), source.lineKey(),
                source.reliable(), source.occurrences(), source.sourceProductAmount(), source.purchaseCount(),
                source.purchaseUnit(), source.sourceSku(), source.sourceProductName(), parsedAmountSource, specQuantity, specQuantity == null ? null : parsedUnit,
                source.sourceIdentityKey(), sourceOrderTime == null || sourceOrderTime.isBlank() ? null : sourceOrderTime);
        if (source.group() != null && !source.group().isBlank()
                && (source.orderPaid() != null || source.orderShipping() != null)) {
            jdbc.update("""
                    INSERT INTO order_import_amounts(file_key,source_group,order_paid,order_shipping) VALUES(?,?,?,?)
                    ON CONFLICT(file_key,source_group) DO NOTHING
                    """, source.fileKey(), source.group(), source.orderPaid(), source.orderShipping());
        }
    }

    private boolean exists(String query, Object... parameters) {
        return jdbc.queryForObject(query, Integer.class, parameters) > 0;
    }

    private static String parts(String... values) {
        StringBuilder result = new StringBuilder();
        for (String value : values) {
            String part = Objects.toString(value, "");
            result.append(part.length()).append(':').append(part);
        }
        return result.toString();
    }

    private static String hash(String value) {
        return ENCODER.encodeToString(digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String mac(byte[] key, String value) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return ENCODER.encodeToString(mac.doFinal(value.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public enum Match { NEW, EXACT, REVIEW }

    /** These fields may enter a signed preview token. They never contain a source order ID or link. */
    public record Source(String fileKey, int rowNumber, String group, String orderKey, String lineKey, boolean reliable,
                         int occurrences, Double sourceProductAmount, Double orderPaid, Double orderShipping,
                         Double lineProductAmount, Double purchaseCount, String purchaseUnit, String sourceSku, String sourceProductName,
                         String sourceIdentityKey) {
        private Source withOccurrences(int count) {
            return new Source(fileKey, rowNumber, group, orderKey, lineKey, reliable, count, sourceProductAmount, orderPaid,
                    orderShipping, lineProductAmount, purchaseCount, purchaseUnit, sourceSku, sourceProductName, sourceIdentityKey);
        }
    }

    public record PreviewData(Source source, String owner, Double amount, Double paid, Double shipping, String amountSource,
                              String amountReview, String specReview, Double quantity, String unit, String targetUnit,
                              String normalizedName, String ruleCode, String normalizationStatus, String sourceOrderTime) { }
}
