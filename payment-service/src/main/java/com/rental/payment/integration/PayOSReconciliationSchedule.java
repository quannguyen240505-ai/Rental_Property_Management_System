package com.rental.payment.integration;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "PAYOS_RECONCILIATION_ENABLED", havingValue = "true")
class PayOSReconciliationSchedule {
    private final ObjectProvider<PayOSPaymentProvider> provider;
    private final PayOSReconciliationService reconciliation;
    private final int batchSize;

    PayOSReconciliationSchedule(ObjectProvider<PayOSPaymentProvider> provider, PayOSReconciliationService reconciliation,
                                 @Value("${PAYOS_RECONCILIATION_BATCH_SIZE:10}") int batchSize) {
        if (batchSize < 1 || batchSize > 50) throw new IllegalArgumentException("Invalid payOS reconciliation batch size");
        this.provider = provider;
        this.reconciliation = reconciliation;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${PAYOS_RECONCILIATION_INTERVAL_MS:30000}")
    void reconcile() {
        var adapter = provider.getIfUnique();
        if (adapter != null) reconciliation.runBatch(adapter, batchSize);
    }
}
