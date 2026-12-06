package com.jtxw.familyagent.infrastructure.persistence;

import com.jtxw.familyagent.domain.model.ImportLineSource;
import com.jtxw.familyagent.domain.model.RawPurchaseRecord;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * @Author: jtxw
 * @Date: 2026/12/06 14:03:55
 * @Description: 验证订单和子订单标识在分摊金额变化时保持稳定
 */
class OrderImportProvenanceTest {
    @Test
    void sourceIdentityUsesTheOrderAndChildInsteadOfTheAllocatedAmount() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        var provenance = new OrderImportProvenance(mock(JdbcTemplate.class), Base64.getEncoder().encodeToString(key));

        var one = provenance.sources("file-a", List.of(product("TEST-100", "CHILD-100", 90D))).get(0);
        var anotherExport = provenance.sources("file-b", List.of(product("TEST-100", "CHILD-100", 45D))).get(0);
        var differentOrder = provenance.sources("file-a", List.of(product("TEST-200", "CHILD-100", 90D))).get(0);

        assertThat(one.reliable()).isTrue();
        assertThat(one.lineKey()).isEqualTo(anotherExport.lineKey()).isNotEqualTo(differentOrder.lineKey());
        assertThat(one.toString()).doesNotContain("TEST-100", "CHILD-100");
        assertThat(provenance.sources("file-a", List.of(product("TEST-100", "", 90D))).get(0).reliable()).isFalse();
    }

    private RawPurchaseRecord product(String order, String child, double amount) {
        return new RawPurchaseRecord("2026-05-01", "taobao", "audit", "猫砂", "4.5kg",
                "", "", 1D, "件", amount, "CNY").withImportSource(
                        new ImportLineSource(2, "1", order, child, "", 1D, "件", amount, amount, 0D));
    }
}
