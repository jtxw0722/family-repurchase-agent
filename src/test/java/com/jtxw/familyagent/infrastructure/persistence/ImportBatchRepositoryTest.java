package com.jtxw.familyagent.infrastructure.persistence;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * @Author: jtxw
 * @Date: 2026/12/06 13:18:49
 * @Description: 验证不存在或已完成的导入批次无法再次写入完成状态
 */
class ImportBatchRepositoryTest {
    @Test
    void aMissingOrAlreadyCompletedBatchFailsTheWrite() {
        var batches = new ImportBatchRepository(mock(JdbcTemplate.class));
        assertThatThrownBy(() -> batches.complete(1, 2, 2, 0))
                .isInstanceOf(IllegalStateException.class);
    }
}
