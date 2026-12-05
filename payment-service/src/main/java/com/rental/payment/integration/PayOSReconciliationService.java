package com.rental.payment.integration;

import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.rental.payment.integration.PayOSPaymentProvider.Inquiry;
import com.rental.payment.integration.PayOSEvidenceStore.Payment;
import com.rental.payment.integration.PayOSEvidenceStore.Transfer;
import com.rental.payment.integration.PaymentEvidenceQueue.Lease;
import com.rental.payment.integration.PaymentEvidenceQueue.Work;

@Service
public class PayOSReconciliationService {
    public static final int MAX_WEBHOOK_BYTES = 256 * 1024;

    private final PayOSCheckoutStore checkouts;
    private final PayOSEvidenceStore evidence;
    private final PaymentEvidenceQueue queue;

    PayOSReconciliationService(PayOSCheckoutStore checkouts, PayOSEvidenceStore evidence, PaymentEvidenceQueue queue) {
        this.checkouts = checkouts;
        this.evidence = evidence;
        this.queue = queue;
    }

    public void receive(PayOSPaymentProvider provider, byte[] body) {
        requireNoTransaction();
        var signed = provider.verifySignedTransfer(body);
        if (signed.registrationProbe()) {
            queue.atomic(() -> evidence.insertTransfer(signed, null));
            return;
        }
        var order = checkouts.byOrderCode(signed.orderCode()).orElseThrow(UnknownOrder::new);
        queue.atomic(() -> {
            var payment = evidence.lockPayment(order.transactionId()).orElseThrow(UnknownOrder::new);
            var saved = evidence.insertTransfer(signed, payment.id());
            var incoming = new Transfer(saved.id(), payment.id(), signed.orderCode(), signed.linkId(), signed.amount(),
                    signed.currency(), signed.reference(), signed.fingerprint());
            if (!saved.sameFinancialFields(incoming)) {
                evidence.record(saved, "REFERENCE_CONFLICT");
                evidence.record(incoming, "REFERENCE_CONFLICT");
                evidence.quarantine(saved.id(), "REFERENCE_CONFLICT");
                return;
            }
            var current = checkouts.byTransaction(payment.id()).orElseThrow(UnknownOrder::new);
            if (!payment.currency().equals(signed.currency())
                    || (current.linkId() != null && !current.linkId().equals(signed.linkId()))) {
                evidence.record(incoming, "CALLBACK_IDENTITY_MISMATCH");
                evidence.quarantine(saved.id(), "CALLBACK_IDENTITY_MISMATCH");
            }
        });
    }

    void runBatch(PayOSPaymentProvider provider, int limit) {
        requireNoTransaction();
        evidence.enqueue(limit);
        process(provider, Work.INBOX, limit);
        process(provider, Work.INQUIRY, limit);
    }

    void process(PayOSPaymentProvider provider, Work work, int limit) {
        requireNoTransaction();
        if (work == Work.OUTBOX) throw new IllegalArgumentException("Use the outbox dispatcher");
        for (int i = 0; i < limit; i++) {
            var available = queue.claim(work);
            if (available.isEmpty()) return;
            var lease = available.get();
            try {
                var transfer = work == Work.INBOX ? evidence.transfer(lease.id()).orElseThrow() : null;
                UUID id = transfer == null ? UUID.fromString(lease.id()) : transfer.transactionId();
                if (checkouts.byTransaction(id).isEmpty()) {
                    queue.atomic(() -> {
                        if (!queue.lockCurrent(lease)) return;
                        evidence.record(id, "LEGACY_WITHOUT_PAYOS_MAPPING", "legacy", null, null, null, null, null, null);
                        queue.manual(lease, "LEGACY_WITHOUT_PAYOS_MAPPING");
                    });
                    continue;
                }
                Inquiry result = provider.queryEvidence(id);
                queue.atomic(() -> {
                    var payment = evidence.lockPayment(id).orElseThrow();
                    if (queue.lockCurrent(lease)) apply(lease, payment, result);
                });
            } catch (PaymentProvider.Unavailable ex) {
                retryFailure(lease, ex.failure().name());
            } catch (RuntimeException ex) {
                // Persist an allowlisted error. Database or JSON exceptions can contain sensitive fields.
                retryFailure(lease, "PROCESSING_ERROR");
            }
        }
    }

    private void retryFailure(Lease lease, String reason) {
        if (lease.attempt() < PaymentEvidenceQueue.MAX_ATTEMPTS) {
            queue.retry(lease, reason);
            return;
        }
        queue.atomic(() -> {
            if (lease.work() == Work.INBOX) {
                var transfer = evidence.transfer(lease.id()).orElseThrow();
                evidence.lockPayment(transfer.transactionId());
                if (!queue.lockCurrent(lease)) return;
                evidence.record(transfer, "INBOX_RETRY_EXHAUSTED");
            } else {
                UUID id = UUID.fromString(lease.id());
                evidence.lockPayment(id);
                if (!queue.lockCurrent(lease)) return;
                evidence.record(id, "INQUIRY_RETRY_EXHAUSTED", "inquiry", null, null, null, null, null, null);
            }
            queue.manual(lease, reason);
        });
    }

    private void apply(Lease lease, Payment payment, Inquiry result) {
        if ("SUCCESS".equals(payment.status()) && !evidence.hasOutbox(payment.id())) {
            report(lease, result, "LEGACY_SUCCESS_WITHOUT_OUTBOX", false);
            return;
        }
        if (!payment.id().equals(result.transactionId()) || payment.amount() != result.expectedAmount()
                || !payment.currency().equals(result.currency())) {
            report(lease, result, "INQUIRY_IDENTITY_MISMATCH", false);
            return;
        }
        if (result.outcome() != PayOSPaymentProvider.InquiryOutcome.EXACT) {
            switch (result.outcome()) {
                case WAIT -> {
                    if ("SUCCESS".equals(payment.status())) queue.done(lease);
                    else if (lease.attempt() >= PaymentEvidenceQueue.MAX_ATTEMPTS) {
                        report(lease, result, "PAYMENT_NOT_CONFIRMED", false);
                    } else queue.retry(lease, "PAYMENT_NOT_CONFIRMED");
                }
                case PARTIAL -> report(lease, result, "UNDERPAID", true);
                case ZERO_FUNDS -> {
                    // A signed report of funds contradicts a zero-funds result. Never emit release evidence then.
                    if ("SUCCESS".equals(payment.status()) || !evidence.transfers(payment.id()).isEmpty()) {
                        report(lease, result, "ZERO_FUNDS_CONTRADICTION", false);
                    } else {
                        String reason = payment.eligible() ? "VERIFIED_ZERO_FUNDS_" + result.providerStatus()
                                : "LEGACY_OR_NO_RESERVATION_ZERO_FUNDS";
                        report(lease, result, reason, false);
                    }
                }
                case OVERPAID, TERMINAL_FUNDS, INCONSISTENT, UNKNOWN ->
                        report(lease, result, result.outcome().name(), false);
                default -> throw new IllegalStateException("Unexpected inquiry outcome");
            }
            return;
        }

        var callbacks = evidence.transfers(payment.id());
        if (evidence.hasIntegrityCase(payment.id())) {
            queue.manual(lease, "INTEGRITY_RECONCILIATION_REQUIRED");
            return;
        }
        if (!callbacks.isEmpty() && result.transfers().isEmpty()) {
            if (lease.attempt() >= PaymentEvidenceQueue.MAX_ATTEMPTS) {
                report(lease, result, "TRANSFER_REFERENCE_UNAVAILABLE", false);
            } else {
                queue.retry(lease, "TRANSFER_REFERENCE_UNAVAILABLE");
            }
            return;
        }
        for (var transfer : callbacks) {
            if (transfer.orderCode() != result.orderCode() || !result.linkId().equals(transfer.linkId())
                    || !result.currency().equals(transfer.currency())
                    || !Objects.equals(result.transfers().get(transfer.reference()), transfer.amount())) {
                evidence.record(transfer, "REFERENCE_MISMATCH");
                queue.manual(lease, "REFERENCE_MISMATCH");
                return;
            }
        }
        if ("SUCCESS".equals(payment.status())) {
            queue.done(lease);
            return;
        }
        if (!payment.eligible() || !("PENDING".equals(payment.status()) || "TIMEOUT".equals(payment.status()))) {
            report(lease, result, "REQUIRES_LEGACY_OR_RESERVATION_RECONCILIATION", false);
            return;
        }
        String reference = result.transfers().size() == 1 ? result.transfers().keySet().iterator().next() : null;
        evidence.promote(payment, result, reference, !callbacks.isEmpty());
        queue.done(lease);
    }

    private void report(Lease lease, Inquiry result, String reason, boolean retry) {
        evidence.record(result, reason, result.linkId() + ":" + result.receivedAmount() + ":" + result.providerStatus());
        if (retry) queue.retry(lease, reason);
        else queue.manual(lease, reason);
    }

    public static class UnknownOrder extends RuntimeException {}

    static void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Payment evidence I/O must run outside a database transaction");
        }
    }
}
