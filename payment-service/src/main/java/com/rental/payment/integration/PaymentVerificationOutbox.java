package com.rental.payment.integration;

import java.util.UUID;
import org.springframework.stereotype.Service;
import com.rental.payment.integration.PaymentEvidenceQueue.Work;
import tools.jackson.databind.json.JsonMapper;

/** Durable Payment outbox; only a fully validated committed Billing ACK completes local delivery. */
@Service
class PaymentVerificationOutbox {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private record PaymentEvent(UUID eventId, String eventType, int schemaVersion, UUID paymentTransactionId,
                                UUID invoiceId, UUID propertyId, UUID reservationId, long amount, String currency,
                                String provider, long orderCode, String paymentLinkId, String providerReference,
                                String verifiedAt) {}

    interface Delivery {
        BillingWorkloadTransport.BillingAck deliver(UUID eventId, String payload);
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
                String payload = evidence.payload(lease.id());
                var ack = transport.deliver(eventId, payload);
                if (ack == null) {
                    queue.retry(lease, "BILLING_ACK_MISSING");
                    continue;
                }
                if (!BillingWorkloadTransport.validAck(payload, eventId, ack)) {
                    finishManual(lease, "BILLING_ACK_INVALID");
                    continue;
                }
                queue.atomic(() -> {
                    if (!queue.lockCurrent(lease)) return;
                    PaymentEvent event = JSON.readValue(payload, PaymentEvent.class);
                    if (!evidence.markBillingApplied(event.paymentTransactionId(), event.reservationId(),
                            event.amount(), event.currency(), ack.appliedAt())) {
                        queue.manual(lease, "BILLING_ACK_LOCAL_BINDING_MISMATCH");
                        return;
                    }
                    queue.done(lease);
                });
            } catch (BillingWorkloadTransport.PermanentFailure ex) {
                finishManual(lease, ex.status == 409 ? "BILLING_CONFLICT" : "BILLING_PROTOCOL_REJECTED");
            } catch (RuntimeException ex) {
                queue.retry(lease, "BILLING_DELIVERY_UNAVAILABLE");
            }
        }
    }

    private void finishManual(PaymentEvidenceQueue.Lease lease, String reason) {
        queue.atomic(() -> {
            if (queue.lockCurrent(lease)) queue.manual(lease, reason);
        });
    }
}
