package com.rental.billing.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.repository.InvoiceRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PaymentExtensionService {
    public enum Status { PENDING, APPROVED, REJECTED, CLOSED_PAID }
    public enum Decision { APPROVED, REJECTED }

    public record Extension(UUID id, UUID invoiceId, UUID tenantUserId, String reason,
            LocalDate requestedDueDate, LocalDate dueDateBeforeRequest, Status status,
            Instant createdAt, Instant reviewedAt, UUID reviewedBy, String reviewReason) {}

    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;

    public PaymentExtensionService(InvoiceRepository invoices, JdbcTemplate jdbc) {
        this.invoices = invoices;
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Extension request(UUID invoiceId, String reason, LocalDate requestedDate, Authentication auth) {
        String tenant = BillingAccess.tenant(auth);
        String normalized = normalizeReason(reason);
        Invoice invoice = lock(invoiceId);
        requireTenantInvoice(invoice, tenant);
        requirePayable(invoice);
        if (!validDate(invoice, requestedDate)) {
            throw error(HttpStatus.BAD_REQUEST, "INVALID_EXTENSION_DATE");
        }
        UUID id = UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO invoice_payment_extensions
                    (id, invoice_id, tenant_user_id, reason, requested_due_date, due_date_before_request, status, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'PENDING', UTC_TIMESTAMP(6))
                    """, id.toString(), invoice.getId(), tenant, normalized, requestedDate, invoice.getDueDate());
        } catch (DuplicateKeyException ex) {
            throw error(HttpStatus.CONFLICT, "EXTENSION_ALREADY_PENDING");
        }
        return find(invoiceId, id);
    }

    @Transactional(readOnly = true)
    public List<Extension> history(UUID invoiceId, Authentication auth) {
        String user = BillingAccess.user(auth);
        boolean owner = BillingAccess.role(auth, "OWNER");
        if (!owner) BillingAccess.tenant(auth);
        Invoice invoice = invoices.findById(invoiceId.toString())
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND"));
        if (!owner) {
            requireTenantInvoice(invoice, user);
            if (invoice.getStatus() == InvoiceStatus.DRAFT || invoice.getStatus() == InvoiceStatus.CANCELLED) {
                throw error(HttpStatus.FORBIDDEN, "FORBIDDEN");
            }
        }
        return jdbc.query("""
                SELECT * FROM invoice_payment_extensions
                WHERE invoice_id = ? ORDER BY created_at DESC, id DESC
                """, PaymentExtensionService::map, invoice.getId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Extension review(UUID invoiceId, UUID requestId, Decision decision, String reason, Authentication auth) {
        String owner = BillingAccess.owner(auth);
        String normalized = normalizeReason(reason);
        Invoice invoice = lock(invoiceId);
        Extension request = find(invoiceId, requestId);
        if (request.status() != Status.PENDING) {
            if (request.status().name().equals(decision.name())
                    && UUID.fromString(owner).equals(request.reviewedBy())
                    && normalized.equals(request.reviewReason())) {
                return request;
            }
            throw error(HttpStatus.CONFLICT, "EXTENSION_ALREADY_RESOLVED");
        }
        requirePayable(invoice);
        if (decision == Decision.APPROVED) {
            if (!request.dueDateBeforeRequest().equals(invoice.getDueDate())
                    || !validDate(invoice, request.requestedDueDate())) {
                throw error(HttpStatus.CONFLICT, "EXTENSION_DATE_NO_LONGER_VALID");
            }
            invoice.extendPaymentDeadline(request.requestedDueDate());
        }
        jdbc.update("""
                UPDATE invoice_payment_extensions
                SET status = ?, reviewed_at = UTC_TIMESTAMP(6), reviewed_by = ?, review_reason = ?
                WHERE id = ?
                """, decision.name(), owner, normalized, requestId.toString());
        return find(invoiceId, requestId);
    }

    // Invoked in the same transaction that holds the invoice lock and records full payment.
    static void closeForPaidInvoice(JdbcTemplate jdbc, String invoiceId) {
        jdbc.update("""
                UPDATE invoice_payment_extensions
                SET status = 'CLOSED_PAID', reviewed_at = UTC_TIMESTAMP(6), review_reason = 'INVOICE_PAID'
                WHERE pending_invoice_id = ?
                """, invoiceId);
    }

    private Invoice lock(UUID invoiceId) {
        return invoices.findByIdForUpdate(invoiceId.toString())
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND"));
    }

    private Extension find(UUID invoiceId, UUID requestId) {
        return jdbc.query("SELECT * FROM invoice_payment_extensions WHERE invoice_id = ? AND id = ?",
                PaymentExtensionService::map, invoiceId.toString(), requestId.toString()).stream().findFirst()
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "EXTENSION_NOT_FOUND"));
    }

    private static Extension map(ResultSet row, int index) throws SQLException {
        String reviewer = row.getString("reviewed_by");
        return new Extension(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("invoice_id")),
                UUID.fromString(row.getString("tenant_user_id")), row.getString("reason"),
                row.getObject("requested_due_date", LocalDate.class), row.getObject("due_date_before_request", LocalDate.class),
                Status.valueOf(row.getString("status")), utcInstant(row, "created_at"), utcInstant(row, "reviewed_at"),
                reviewer == null ? null : UUID.fromString(reviewer), row.getString("review_reason"));
    }

    private static Instant utcInstant(ResultSet row, String column) throws SQLException {
        LocalDateTime value = row.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static boolean validDate(Invoice invoice, LocalDate date) {
        return date != null && date.getYear() <= 9999 && date.isAfter(invoice.getDueDate())
                && !date.isBefore(Invoice.businessDate());
    }

    private static String normalizeReason(String reason) {
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw error(HttpStatus.BAD_REQUEST, "INVALID_EXTENSION_REASON");
        }
        return reason.strip();
    }

    private static void requirePayable(Invoice invoice) {
        if (!invoice.hasOutstandingPayment() || invoice.getDueDate() == null) {
            throw error(HttpStatus.CONFLICT, "INVOICE_NOT_EXTENDABLE");
        }
    }

    private static void requireTenantInvoice(Invoice invoice, String tenant) {
        if (!tenant.equals(invoice.getTenantUserId())) {
            throw error(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
    }

    private static ResponseStatusException error(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }
}
