package com.jtxw.familyagent.domain.model;

import java.time.LocalDate;
import java.util.List;

/**
 * @Author: jtxw
 * @Date: 2026/12/05 13:16:38
 * @Description: 汇总导入结果、待审核数量和库存预测更新情况
 */
public final class ImportFeedback {
    private int saved;
    private int automaticallyNormalized;
    private int pending;
    private int excluded;
    private int duplicate;
    private List<EstimateUpdate> estimates = List.of();

    public void recordSaved(boolean included, boolean needsReview) {
        saved++;
        if (needsReview) pending++;
        else if (included) automaticallyNormalized++;
        else excluded++;
    }

    public void recordDuplicates(int count) {
        duplicate += count;
    }

    public void setEstimates(List<EstimateUpdate> updates) {
        estimates = List.copyOf(updates);
    }

    public int getSaved() { return saved; }
    public int getAutomaticallyNormalized() { return automaticallyNormalized; }
    public int getPending() { return pending; }
    public int getExcluded() { return excluded; }
    public int getDuplicate() { return duplicate; }
    public List<EstimateUpdate> getEstimates() { return estimates; }

    public enum State { READY, INSUFFICIENT, UNTRACKED, FAILED }

    public record EstimateUpdate(Long normalizedProductId, String normalizedName, State state,
                                 Integer sampleCount, String sampleLabel, LocalDate reminderDate) { }
}
