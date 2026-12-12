package com.rental.billing.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.rental.billing.config.BillingOwnerLookup;
import com.rental.billing.entity.Invoice;
import com.rental.billing.notification.FinanceNotifications;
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
    private static final int MAX_APPROVALS = 2;
    private static final int MAX_EXTENSION_DAYS = 15;
    public enum Status { PENDING, APPROVED, REJECTED, CLOSED_PAID }
    public enum Decision { APPROVED, REJECTED }

    public record Extension(UUID id, UUID invoiceId, UUID tenantUserId, String reason,
            LocalDate requestedDueDate, LocalDate dueDateBeforeRequest, Status status,
            Instant createdAt, Instant reviewedAt, UUID reviewedBy, String reviewReason) {}

    public record Details(LocalDate originalDueDate, LocalDate effectiveDueDate, LocalDate maxDueDate,
            LocalDate earliestRequestedDueDate, long approvedCount, long remainingApprovals, List<Extension> history) {}

    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;
    private final ManualPaymentOwnerScope ownerScope;

    private final BillingOwnerLookup ownerLookup;
    private final FinanceNotifications notifications;

    public PaymentExtensionService(InvoiceRepository invoices, JdbcTemplate jdbc, ManualPaymentOwnerScope ownerScope,
            BillingOwnerLookup ownerLookup, FinanceNotifications notifications) {
        this.ownerLookup = ownerLookup;
        this.notifications = notifications;
        this.invoices = invoices;
        this.jdbc = jdbc;
        this.ownerScope = ownerScope;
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
        requireCapacity(invoice, requestedDate);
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
        var recipient = ownerLookup.lookup();
        if (recipient.status() != BillingOwnerLookup.Status.FOUND || recipient.ownerUserId() == null) {
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "EXTENSION_OWNER_LOOKUP_" + recipient.status());
        }
        Extension pending = find(invoiceId, id);
        notifications.extensionRequested(invoice, pending, recipient.ownerUserId());
        return pending;
    }

    @Transactional(readOnly = true)
    public List<Extension> history(UUID invoiceId, Authentication auth) {
        return readHistory(requireHistoryAccess(invoiceId, auth));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Details details(UUID invoiceId, Authentication auth) {
        Invoice invoice = requireHistoryAccess(invoiceId, auth);
        List<Extension> history = readHistory(invoice);
        long approved = history.stream().filter(row -> row.status() == Status.APPROVED).count();
        return new Details(invoice.getOriginalDueDate(), invoice.getDueDate(), maxDueDate(invoice),
                invoice.getDueDate() == null ? null : earliestDate(invoice), approved,
                Math.max(0, MAX_APPROVALS - approved), history);
    }

    private Invoice requireHistoryAccess(UUID invoiceId, Authentication auth) {
        String user = BillingAccess.user(auth);
        boolean owner = BillingAccess.role(auth, "OWNER");
        if (!owner) BillingAccess.tenant(auth);
        Invoice invoice = invoices.findById(invoiceId.toString())
                .orElseThrow(() -> error(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND"));
        if (owner) {
            ownerScope.require(user, invoice.getPropertyId());
        } else {
            requireTenantInvoice(invoice, user);
            if (invoice.getStatus() == InvoiceStatus.DRAFT || invoice.getStatus() == InvoiceStatus.CANCELLED) {
                throw error(HttpStatus.FORBIDDEN, "FORBIDDEN");
            }
        }
        return invoice;
    }

    private List<Extension> readHistory(Invoice invoice) {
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
        ownerScope.require(owner, invoice.getPropertyId());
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
            requireCapacity(invoice, request.requestedDueDate());
            invoice.extendPaymentDeadline(request.requestedDueDate());
        }
        jdbc.update("""
                UPDATE invoice_payment_extensions
                SET status = ?, reviewed_at = UTC_TIMESTAMP(6), reviewed_by = ?, review_reason = ?
                WHERE id = ?
                """, decision.name(), owner, normalized, requestId.toString());
        Extension resolved = find(invoiceId, requestId);
        notifications.extensionResolved(invoice, resolved);
        return resolved;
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
        return date != null && date.getYear() <= 9999 && !date.isBefore(earliestDate(invoice));
    }

    private static LocalDate earliestDate(Invoice invoice) {
        LocalDate tomorrowFromDue = invoice.getDueDate().plusDays(1);
        LocalDate today = Invoice.businessDate();
        return today.isAfter(tomorrowFromDue) ? today : tomorrowFromDue;
    }

    private static LocalDate maxDueDate(Invoice invoice) {
        return invoice.getOriginalDueDate() == null ? null : invoice.getOriginalDueDate().plusDays(MAX_EXTENSION_DAYS);
    }

    // Both callers hold the same invoice write lock as payment and other extension mutations.
    private void requireCapacity(Invoice invoice, LocalDate requestedDate) {
        LocalDate max = maxDueDate(invoice);
        if (max == null) throw error(HttpStatus.CONFLICT, "EXTENSION_INITIAL_DUE_DATE_MISSING");
        long approved = java.util.Objects.requireNonNull(jdbc.queryForObject("""
                SELECT COUNT(*) FROM invoice_payment_extensions
                WHERE invoice_id = ? AND status = 'APPROVED'
                """, Long.class, invoice.getId()));
        if (approved >= MAX_APPROVALS) throw error(HttpStatus.CONFLICT, "EXTENSION_APPROVAL_LIMIT_REACHED");
        if (requestedDate.isAfter(max)) throw error(HttpStatus.CONFLICT, "EXTENSION_MAX_DUE_DATE_EXCEEDED");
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
