package com.rental.billing.service;

import com.rental.billing.entity.Invoice;
import com.rental.billing.repository.InvoiceRepository;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PartialPaymentApprovalService {
    public record Request(@NotNull @Positive Long amount, @NotBlank @Size(max = 500) String reason) {}

    public enum Status { AVAILABLE, USED }

    public record Approval(UUID id, UUID invoiceId, UUID propertyId, UUID approvedBy, long amount,
                           String reason, LocalDateTime approvedAt, Status status, UUID applicationId) {}

    private static final String SELECT = """
            SELECT p.*, a.id AS application_id
            FROM partial_payment_approvals p
            LEFT JOIN payment_applications a ON a.partial_approval_id = p.id
            """;

    private final InvoiceRepository invoices;
    private final ManualPaymentOwnerScope scope;
    private final JdbcTemplate jdbc;

    public PartialPaymentApprovalService(InvoiceRepository invoices, ManualPaymentOwnerScope scope, JdbcTemplate jdbc) {
        this.invoices = invoices;
        this.scope = scope;
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Approval approve(UUID invoiceId, UUID approvalId, Request request, Authentication auth) {
        String owner = BillingAccess.owner(auth);
        if (approvalId == null || request == null || request.amount() == null || request.amount() <= 0
                || request.reason() == null || request.reason().isBlank() || request.reason().length() > 500) {
            throw error(HttpStatus.BAD_REQUEST, "INVALID_PARTIAL_PAYMENT_APPROVAL");
        }
        var invoice = invoices.findByIdForUpdate(invoiceId.toString()).orElseThrow(PartialPaymentApprovalService::missingInvoice);
        scope.require(owner, invoice.getPropertyId());
        String reason = request.reason().strip();
        var prior = byId(jdbc, approvalId);
        if (prior != null) return match(prior, invoiceId, owner, request.amount(), reason);
        if (!invoice.hasOutstandingPayment() || request.amount() >= invoice.getTotalAmount() - invoice.getPaidAmount()) {
            throw error(HttpStatus.CONFLICT, "APPROVAL_AMOUNT_MUST_BE_PARTIAL");
        }
        // Different invoices can race on the same client-generated approval UUID.
        jdbc.update("""
                INSERT INTO partial_payment_approvals (id, invoice_id, property_id, approved_by, amount, reason, approved_at)
                VALUES (?, ?, ?, ?, ?, ?, UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE id = partial_payment_approvals.id
                """, approvalId.toString(), invoice.getId(), invoice.getPropertyId(), owner, request.amount(), reason);
        return match(byId(jdbc, approvalId), invoiceId, owner, request.amount(), reason);
    }

    @Transactional(readOnly = true)
    public List<Approval> list(UUID invoiceId, Authentication auth) {
        String owner = BillingAccess.owner(auth);
        var invoice = invoices.findById(invoiceId.toString()).orElseThrow(PartialPaymentApprovalService::missingInvoice);
        scope.require(owner, invoice.getPropertyId());
        return read(jdbc, SELECT + " WHERE p.invoice_id = ? ORDER BY p.approved_at DESC, p.id DESC", invoice.getId());
    }

    // Called under the invoice write lock before any ledger mutation.
    static String rejection(JdbcTemplate jdbc, UUID id, Invoice invoice, long amount) {
        var approval = byId(jdbc, id);
        if (approval == null || !invoice.getId().equals(approval.invoiceId().toString())
                || !invoice.getPropertyId().equals(approval.propertyId().toString())) {
            return "PARTIAL_PAYMENT_APPROVAL_NOT_MATCHED";
        }
        if (approval.amount() != amount) return "PARTIAL_PAYMENT_APPROVAL_AMOUNT_MISMATCH";
        return approval.status() == Status.USED ? "PARTIAL_PAYMENT_APPROVAL_ALREADY_USED" : null;
    }

    private static Approval byId(JdbcTemplate jdbc, UUID id) {
        return read(jdbc, SELECT + " WHERE p.id = ?", id.toString()).stream().findFirst().orElse(null);
    }

    private static List<Approval> read(JdbcTemplate jdbc, String sql, String value) {
        return jdbc.query(sql, (row, index) -> {
            String application = row.getString("application_id");
            return new Approval(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("invoice_id")),
                    UUID.fromString(row.getString("property_id")), UUID.fromString(row.getString("approved_by")),
                    row.getLong("amount"), row.getString("reason"), row.getObject("approved_at", LocalDateTime.class),
                    application == null ? Status.AVAILABLE : Status.USED,
                    application == null ? null : UUID.fromString(application));
        }, value);
    }

    private Approval match(Approval prior, UUID invoiceId, String owner, long amount, String reason) {
        if (!invoiceId.equals(prior.invoiceId()) || !owner.equals(prior.approvedBy().toString())
                || amount != prior.amount() || !reason.equals(prior.reason())) {
            throw error(HttpStatus.CONFLICT, "APPROVAL_ID_REUSED");
        }
        return prior;
    }

    private static ResponseStatusException missingInvoice() {
        return error(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND");
    }

    private static ResponseStatusException error(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }
}
