package com.jtxw.familyagent.application;

import com.jtxw.familyagent.domain.model.ImportFeedback;
import com.jtxw.familyagent.domain.model.ImportFeedback.EstimateUpdate;
import com.jtxw.familyagent.domain.model.ImportFeedback.State;
import com.jtxw.familyagent.infrastructure.persistence.InventoryRepository.ImportTarget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * @Author: jtxw
 * @Date: 2026/12/05 16:07:43
 * @Description: 在事务提交后刷新受影响商品的库存预测
 */
@Service
public class ImportedPurchaseRefresh {
    private static final Logger LOG = LoggerFactory.getLogger(ImportedPurchaseRefresh.class);
    private final InventoryApplicationService inventory;

    public ImportedPurchaseRefresh(InventoryApplicationService inventory) {
        this.inventory = inventory;
    }

    public void afterCommit(Collection<Product> affected, ImportFeedback feedback) {
        if (affected.isEmpty()) return;
        Set<Product> products = Set.copyOf(affected);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                refresh(products, feedback);
            }
        });
    }

    private void refresh(Set<Product> products, ImportFeedback feedback) {
        List<ImportTarget> targets;
        try {
            targets = inventory.importTargets(products);
        } catch (RuntimeException failure) {
            LOG.warn("Unable to look up inventory for {} imported products ({})", products.size(), failure.getClass().getSimpleName());
            feedback.setEstimates(products.stream().map(product -> new EstimateUpdate(null,
                    product.normalizedName(), State.FAILED, null, null, null)).toList());
            return;
        }
        feedback.setEstimates(targets.stream().map(this::refreshTarget).toList());
    }

    private EstimateUpdate refreshTarget(ImportTarget target) {
        if (target.inventoryId() == null) {
            return new EstimateUpdate(target.productId(), target.name(), State.UNTRACKED, null, null, null);
        }
        try {
            return inventory.refreshImportedPrediction(target);
        } catch (RuntimeException failure) {
            LOG.warn("Unable to refresh inventory prediction for product {} ({})",
                    target.productId(), failure.getClass().getSimpleName());
            return new EstimateUpdate(target.productId(), target.name(), State.FAILED, null, null, null);
        }
    }

    public record Product(String ruleCode, String normalizedName) { }
}
