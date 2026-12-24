package com.rental.payment.integration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Billing delivery remains opt-in until workload credentials and the Billing gate are deployed together. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "payment.billing-outbox-enabled", havingValue = "true")
class PaymentBillingOutboxSchedule {
    private final PaymentVerificationOutbox outbox;
    private final BillingWorkloadTransport billing;
    private final int batchSize;

    PaymentBillingOutboxSchedule(PaymentVerificationOutbox outbox, BillingWorkloadTransport billing,
                                 @Value("${PAYMENT_BILLING_OUTBOX_BATCH_SIZE:10}") int batchSize) {
        if (batchSize < 1 || batchSize > 50) throw new IllegalArgumentException("Invalid Billing outbox batch size");
        this.outbox = outbox;
        this.billing = billing;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${PAYMENT_BILLING_OUTBOX_INTERVAL_MS:30000}")
    void dispatch() {
        outbox.dispatch(billing, batchSize);
    }
}
