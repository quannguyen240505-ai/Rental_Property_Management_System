package com.rental.payment.integration;

import java.util.UUID;
import org.springframework.stereotype.Service;
import com.rental.payment.integration.PaymentEvidenceQueue.Work;

/** SOA-13B has no runtime transport binding. Delivery does not acknowledge Billing ledger application. */
@Service
class PaymentVerificationOutbox {
    interface Delivery {
        UUID deliver(UUID eventId, String payload);
    }

    private final PaymentEvidenceQueue queue;
    private final PayOSEvidenceStore evidence;

    PaymentVerificationOutbox(PaymentEvidenceQueue queue, PayOSEvidenceStore evidence) {
        this.queue = queue;
        this.evidence = evidence;
    }

    void dispatch(Delivery transport, int limit) {
        PayOSReconciliationService.requireNoTransaction();
        for (int i = 0; i < limit; i++) {
            var work = queue.claim(Work.OUTBOX);
            if (work.isEmpty()) return;
            var lease = work.get();
            UUID eventId = UUID.fromString(lease.id());
            try {
                UUID ack = transport.deliver(eventId, evidence.payload(lease.id()));
                if (eventId.equals(ack)) queue.done(lease);
                else queue.retry(lease, "DELIVERY_ACK_MISSING");
            } catch (RuntimeException ex) {
                queue.retry(lease, "DELIVERY_UNAVAILABLE");
            }
        }
    }
}
