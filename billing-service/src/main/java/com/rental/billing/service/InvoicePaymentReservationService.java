package com.rental.billing.service;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import com.rental.billing.entity.Invoice;
import com.rental.billing.repository.InvoiceRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Domain entry points for a trusted Payment workload. The HTTP routes are locked in SOA-13A. */
@Service
public class InvoicePaymentReservationService {
    public enum Status { RESERVED, CHECKOUT_STARTED, RELEASED, REJECTED, APPLIED }

    public record Request(UUID invoiceId, UUID paymentTransactionId, UUID tenantUserId, long amount, String currency) {}

    public record Reservation(UUID reservationId, Request request, Status status, LocalDateTime createdAt,
                              LocalDateTime resolvedAt, String resolutionReason) {
        public long reservedAmount() {
            return status == Status.REJECTED ? 0 : request.amount();
        }
    }

    public enum TerminalStatus { CANCELLED, EXPIRED, FAILED }

    /** Evidence supplied only by the trusted reconciliation workflow after authenticated provider inquiry. */
    public record VerifiedClosure(UUID paymentTransactionId, TerminalStatus status, long amountReceived,
                                  String evidenceReference) {}

    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;

    public InvoicePaymentReservationService(InvoiceRepository invoices, JdbcTemplate jdbc) {
        this.invoices = invoices;
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reservation reserve(Request request) {
        if (request == null || request.invoiceId() == null || request.tenantUserId() == null
                || request.paymentTransactionId() == null || request.amount() <= 0 || !"VND".equals(request.currency())) {
            throw error(HttpStatus.BAD_REQUEST, "INVALID_RESERVATION");
        }
        Invoice invoice = lockInvoice(request.invoiceId());
        requireTenant(invoice, request);
        var prior = find(request.paymentTransactionId());
        if (prior.isPresent()) return match(prior.get(), request);

        String reason = rejectionReason(invoice, request.amount());
        try {
            jdbc.update("""
                    INSERT INTO invoice_payment_reservations
                        (id, invoice_id, payment_transaction_id, tenant_user_id, requested_amount, currency,
                         status, resolved_at, resolution_reason)
                    VALUES (?, ?, ?, ?, ?, ?, ?, IF(? IS NULL, NULL, CURRENT_TIMESTAMP(6)), ?)
                    """, UUID.randomUUID().toString(), invoice.getId(), request.paymentTransactionId().toString(),
                    request.tenantUserId().toString(), request.amount(), request.currency(),
                    reason == null ? Status.RESERVED.name() : Status.REJECTED.name(), reason, reason);
        } catch (DuplicateKeyException ex) {
            // A different invoice can race with the same transaction ID under a different invoice lock.
            return match(find(request.paymentTransactionId()).orElseThrow(
                    () -> error(HttpStatus.CONFLICT, "INVOICE_RESERVATION_IN_PROGRESS")), request);
        }
        return requireReservation(request.paymentTransactionId());
    }

    @Transactional(readOnly = true)
    public Optional<Reservation> find(UUID transactionId) {
        return jdbc.query("""
                SELECT id, invoice_id, payment_transaction_id, tenant_user_id, requested_amount, currency,
                       status, created_at, resolved_at, resolution_reason
                FROM invoice_payment_reservations WHERE payment_transaction_id = ?
                """, (row, index) -> new Reservation(
                UUID.fromString(row.getString("id")),
                new Request(UUID.fromString(row.getString("invoice_id")),
                        UUID.fromString(row.getString("payment_transaction_id")),
                        UUID.fromString(row.getString("tenant_user_id")), row.getLong("requested_amount"),
                        row.getString("currency")),
                Status.valueOf(row.getString("status")), row.getObject("created_at", LocalDateTime.class),
                row.getObject("resolved_at", LocalDateTime.class), row.getString("resolution_reason")),
                transactionId.toString()).stream().findFirst();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reservation prepareCheckout(UUID transactionId, UUID reservationId) {
        var current = lockReservation(transactionId, reservationId);
        if (current.status() == Status.RESERVED) {
            jdbc.update("UPDATE invoice_payment_reservations SET status = 'CHECKOUT_STARTED' WHERE id = ?",
                    reservationId.toString());
        }
        return requireReservation(transactionId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reservation releaseBeforeCheckout(UUID transactionId, UUID reservationId) {
        var current = lockReservation(transactionId, reservationId);
        return release(current, Status.RESERVED, "NO_PROVIDER_ATTEMPT", null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reservation releaseAfterVerifiedClosure(UUID transactionId, UUID reservationId, VerifiedClosure evidence) {
        if (evidence == null || !transactionId.equals(evidence.paymentTransactionId()) || evidence.status() == null
                || evidence.amountReceived() != 0 || evidence.evidenceReference() == null
                || evidence.evidenceReference().isBlank() || evidence.evidenceReference().length() > 120) {
            throw error(HttpStatus.CONFLICT, "ZERO_FUNDS_EVIDENCE_REQUIRED");
        }
        var current = lockReservation(transactionId, reservationId);
        return release(current, Status.CHECKOUT_STARTED, "VERIFIED_ZERO_FUNDS_" + evidence.status().name(),
                evidence.evidenceReference());
    }

    // Caller already holds the invoice lock shared by reserve and manual ledger apply.
    static Optional<String> activeReservation(JdbcTemplate jdbc, String invoiceId) {
        return jdbc.query("SELECT id FROM invoice_payment_reservations WHERE active_invoice_id = ?",
                (row, index) -> row.getString(1), invoiceId).stream().findFirst();
    }

    // The online ledger holds the invoice lock and commits this transition with the ledger application.
    void completeUnderInvoiceLock(UUID transactionId, UUID reservationId, UUID eventId) {
        int updated = jdbc.update("""
                UPDATE invoice_payment_reservations SET status = 'APPLIED', resolved_at = CURRENT_TIMESTAMP(6),
                    resolution_reason = 'ONLINE_LEDGER_APPLIED', resolution_evidence_reference = ?
                WHERE id = ? AND payment_transaction_id = ? AND status = 'CHECKOUT_STARTED'
                """, eventId.toString(), reservationId.toString(), transactionId.toString());
        if (updated != 1) throw new IllegalStateException("Reservation changed during online ledger application");
    }

    private String rejectionReason(Invoice invoice, long amount) {
        if (SettlementInvoiceFence.active(jdbc, invoice.getContractId())) return "CONTRACT_SETTLEMENT_IN_PROGRESS";
        if (!invoice.hasOutstandingPayment()) return "INVOICE_NOT_PAYABLE";
        if (amount != invoice.getTotalAmount() - invoice.getPaidAmount()) {
            return "PAYMENT_AMOUNT_MUST_MATCH_OUTSTANDING";
        }
        return activeReservation(jdbc, invoice.getId()).isPresent() ? "INVOICE_RESERVATION_IN_PROGRESS" : null;
    }

    private Reservation release(Reservation current, Status required, String reason, String evidence) {
        if (current.status() == Status.RELEASED) return current;
        if (current.status() != required) throw error(HttpStatus.CONFLICT, "RESERVATION_RELEASE_NOT_ALLOWED");
        jdbc.update("""
                UPDATE invoice_payment_reservations
                SET status = 'RELEASED', resolved_at = CURRENT_TIMESTAMP(6), resolution_reason = ?,
                    resolution_evidence_reference = ?
                WHERE id = ?
                """, reason, evidence, current.reservationId().toString());
        return requireReservation(current.request().paymentTransactionId());
    }

    private Reservation lockReservation(UUID transactionId, UUID reservationId) {
        var initial = requireReservation(transactionId);
        if (!initial.reservationId().equals(reservationId)) {
            throw error(HttpStatus.CONFLICT, "RESERVATION_ID_MISMATCH");
        }
        lockInvoice(initial.request().invoiceId());
        return requireReservation(transactionId);
    }

    private Reservation requireReservation(UUID transactionId) {
        return find(transactionId).orElseThrow(() -> error(HttpStatus.NOT_FOUND, "RESERVATION_NOT_FOUND"));
    }

    private Invoice lockInvoice(UUID id) {
        return invoices.findByIdForUpdate(id.toString())
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND"));
    }

    private void requireTenant(Invoice invoice, Request request) {
        if (!invoice.getTenantUserId().equals(request.tenantUserId().toString())) {
            throw error(HttpStatus.FORBIDDEN, "INVOICE_ACCESS_REJECTED");
        }
    }

    private Reservation match(Reservation reservation, Request request) {
        if (!reservation.request().equals(request)) {
            throw error(HttpStatus.CONFLICT, "RESERVATION_TRANSACTION_REUSED");
        }
        return reservation;
    }

    private ResponseStatusException error(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }
}
