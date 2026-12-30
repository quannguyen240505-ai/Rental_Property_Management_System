package com.rental.billing.service;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import com.rental.billing.entity.Invoice;
import com.rental.billing.notification.FinanceNotifications;
import com.rental.billing.repository.InvoiceRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/** Internal consumer for verified evidence from the Payment workload. No production transport is registered. */
@Service
public class OnlineInvoicePaymentService {
    private static final JsonMapper JSON = new JsonMapper();
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;

    public record PaymentSucceeded(UUID eventId, String eventType, int schemaVersion, UUID paymentTransactionId,
                                   UUID invoiceId, UUID propertyId, UUID reservationId, long amount, String currency,
                                   String provider, long orderCode, String paymentLinkId, String providerReference,
                                   Instant verifiedAt) {}

    public record Ack(UUID eventId, UUID paymentTransactionId, UUID applicationId, UUID invoiceId,
                      UUID reservationId, long appliedAmount, String currency, LocalDateTime appliedAt) {}

    /** A conflict has durable reconciliation evidence. Only an Ack represents a committed ledger application. */
    public record Decision(Ack ack, String conflictReason) {}

    private record EventBinding(String transactionId, byte[] fingerprint) {}
    private record TransactionDecision(byte[] fingerprint, String applicationId, String reason) {}

    private final InvoiceRepository invoices;
    private final InvoicePaymentReservationService reservations;
    private final JdbcTemplate jdbc;
    private final FinanceNotifications notifications;

    public OnlineInvoicePaymentService(InvoiceRepository invoices, InvoicePaymentReservationService reservations,
                                       JdbcTemplate jdbc, FinanceNotifications notifications) {
        this.invoices = invoices;
        this.reservations = reservations;
        this.jdbc = jdbc;
        this.notifications = notifications;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Decision applyVerified(PaymentSucceeded event) {
        if (event == null || event.eventId() == null || event.paymentTransactionId() == null || event.invoiceId() == null) {
            throw new IllegalArgumentException("Missing PaymentSucceeded identity");
        }
        byte[] fingerprint = fingerprint(event);
        String transactionId = event.paymentTransactionId().toString();
        String eventId = event.eventId().toString();

        // Same first lock as manual apply and reservation transitions.
        var invoice = invoices.findByIdForUpdate(event.invoiceId().toString()).orElse(null);
        jdbc.update("""
                INSERT INTO billing_online_payment_events (event_id, payment_transaction_id, fingerprint)
                VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE event_id = billing_online_payment_events.event_id
                """, eventId, transactionId, fingerprint);
        var binding = jdbc.queryForObject("""
                SELECT payment_transaction_id, fingerprint FROM billing_online_payment_events WHERE event_id = ?
                """, (row, index) -> new EventBinding(row.getString(1), row.getBytes(2)), eventId);
        if (!transactionId.equals(binding.transactionId()) || !Arrays.equals(fingerprint, binding.fingerprint())) {
            return conflict(event, fingerprint, "EVENT_ID_PAYLOAD_CONFLICT");
        }

        jdbc.update("""
                INSERT INTO billing_online_payment_decisions (payment_transaction_id, fingerprint)
                VALUES (?, ?) ON DUPLICATE KEY UPDATE
                    payment_transaction_id = billing_online_payment_decisions.payment_transaction_id
                """, transactionId, fingerprint);
        var prior = jdbc.queryForObject("""
                SELECT fingerprint, application_id, rejection_reason FROM billing_online_payment_decisions
                WHERE payment_transaction_id = ?
                """, (row, index) -> new TransactionDecision(row.getBytes(1), row.getString(2), row.getString(3)),
                transactionId);
        if (!Arrays.equals(fingerprint, prior.fingerprint())) {
            return conflict(event, fingerprint, "PAYMENT_TRANSACTION_PAYLOAD_CONFLICT");
        }
        if (prior.applicationId() != null) return accepted(event.eventId());
        if (prior.reason() != null) return conflict(event, fingerprint, prior.reason());

        String reason = rejection(event, invoice);
        if (reason != null) {
            jdbc.update("""
                    UPDATE billing_online_payment_decisions SET rejection_reason = ? WHERE payment_transaction_id = ?
                    """, reason, transactionId);
            return conflict(event, fingerprint, reason);
        }

        String applicationId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO payment_applications
                    (id, invoice_id, source_type, payment_transaction_id, amount, idempotency_key)
                VALUES (?, ?, 'PAYMENT_SERVICE', ?, ?, ?)
                """, applicationId, invoice.getId(), transactionId, event.amount(), "online-payment:" + transactionId);
        invoice.applyPayment(event.amount());
        invoices.flush();
        reservations.completeUnderInvoiceLock(event.paymentTransactionId(), event.reservationId(), event.eventId());
        PaymentExtensionService.closeForPaidInvoice(jdbc, invoice.getId());
        jdbc.update("""
                UPDATE billing_online_payment_decisions SET application_id = ? WHERE payment_transaction_id = ?
                """, applicationId, transactionId);
        notifications.paymentApplied(invoice, "online", event.paymentTransactionId());
        return accepted(event.eventId());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<Ack> findAck(UUID eventId) {
        return readAck(eventId);
    }

    private Optional<Ack> readAck(UUID eventId) {
        return jdbc.query("""
                SELECT a.id, a.invoice_id, a.payment_transaction_id, a.amount, a.applied_at,
                       r.id AS reservation_id, r.currency
                FROM billing_online_payment_events e
                JOIN billing_online_payment_decisions d ON d.payment_transaction_id = e.payment_transaction_id
                    AND d.fingerprint = e.fingerprint
                JOIN payment_applications a ON a.id = d.application_id AND a.source_type = 'PAYMENT_SERVICE'
                JOIN invoice_payment_reservations r ON r.payment_transaction_id = a.payment_transaction_id
                    AND r.invoice_id = a.invoice_id AND r.status = 'APPLIED'
                WHERE e.event_id = ?
                """, (row, index) -> new Ack(eventId, UUID.fromString(row.getString("payment_transaction_id")),
                UUID.fromString(row.getString("id")), UUID.fromString(row.getString("invoice_id")),
                UUID.fromString(row.getString("reservation_id")), row.getLong("amount"), row.getString("currency"),
                row.getObject("applied_at", LocalDateTime.class)), eventId.toString()).stream().findFirst();
    }

    private Decision accepted(UUID eventId) {
        return new Decision(readAck(eventId).orElseThrow(() -> new IllegalStateException("Ledger ACK missing")), null);
    }

    private String rejection(PaymentSucceeded event, Invoice invoice) {
        if (!validEvidence(event)) return "INVALID_PAYMENT_SUCCEEDED_EVIDENCE";
        if (invoice == null) return "INVOICE_NOT_FOUND";
        if (SettlementInvoiceFence.active(jdbc, invoice.getContractId())) return "CONTRACT_SETTLEMENT_IN_PROGRESS";
        if (!Objects.equals(invoice.getPropertyId(), event.propertyId().toString())) return "PROPERTY_MISMATCH";
        var reservation = reservations.find(event.paymentTransactionId()).orElse(null);
        if (reservation == null || !event.reservationId().equals(reservation.reservationId())
                || !event.invoiceId().equals(reservation.request().invoiceId())
                || !invoice.getTenantUserId().equals(reservation.request().tenantUserId().toString())) {
            return "RESERVATION_IDENTITY_MISMATCH";
        }
        if (!jdbc.queryForList("SELECT id FROM payment_applications WHERE payment_transaction_id = ?", String.class,
                event.paymentTransactionId().toString()).isEmpty()) return "LEGACY_APPLICATION_WITHOUT_ACK";
        if (reservation.status() != InvoicePaymentReservationService.Status.CHECKOUT_STARTED) return "RESERVATION_NOT_READY";
        if (!invoice.hasOutstandingPayment()) return "INVOICE_NOT_PAYABLE";
        if (event.amount() != invoice.getTotalAmount() - invoice.getPaidAmount()
                || reservation.reservedAmount() != event.amount()
                || !event.currency().equals(reservation.request().currency())) return "OUTSTANDING_OR_RESERVATION_AMOUNT_MISMATCH";
        return null;
    }

    private boolean validEvidence(PaymentSucceeded event) {
        return "PaymentSucceeded".equals(event.eventType()) && event.schemaVersion() == 1
                && "PAYOS".equals(event.provider()) && "VND".equals(event.currency())
                && event.reservationId() != null && event.propertyId() != null && event.verifiedAt() != null
                && event.amount() > 0 && event.amount() <= MAX_SAFE_INTEGER
                && event.orderCode() > 0 && event.orderCode() <= MAX_SAFE_INTEGER
                && event.paymentLinkId() != null
                && event.paymentLinkId().matches("[a-fA-F0-9]{32}|[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")
                && (event.providerReference() == null || event.providerReference().matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,119}"));
    }

    private Decision conflict(PaymentSucceeded event, byte[] fingerprint, String reason) {
        jdbc.update("""
                INSERT INTO billing_online_payment_reconciliation (id, event_id, payment_transaction_id, invoice_id,
                    reservation_id, amount, currency, provider_order_code, payment_link_id, fingerprint, reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE id = billing_online_payment_reconciliation.id
                """, UUID.randomUUID().toString(), event.eventId().toString(), event.paymentTransactionId().toString(),
                event.invoiceId().toString(), Objects.toString(event.reservationId(), null), event.amount(),
                event.currency() != null && event.currency().matches("[A-Z]{3}") ? event.currency() : null,
                event.orderCode(), event.paymentLinkId() != null && event.paymentLinkId().matches("[a-fA-F0-9-]{32,36}")
                        ? event.paymentLinkId() : null,
                fingerprint, reason);
        return new Decision(null, reason);
    }

    private byte[] fingerprint(PaymentSucceeded event) {
        // Event ID is a delivery identity. Every other v1 field is part of the financial evidence binding.
        var fields = Arrays.asList(event.eventType(), event.schemaVersion(), event.paymentTransactionId(),
                event.invoiceId(), event.propertyId(), event.reservationId(), event.amount(), event.currency(),
                event.provider(), event.orderCode(), event.paymentLinkId(), event.providerReference(),
                Objects.toString(event.verifiedAt(), null));
        try {
            return MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(fields));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
