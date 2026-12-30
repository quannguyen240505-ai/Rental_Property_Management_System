package com.rental.billing.service;

import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.repository.InvoiceRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
public class InvoicePaymentCollectionService {
    public record Collection(UUID id, UUID invoiceId, UUID propertyId, UUID staffUserId, long amount,
            ManualInvoicePaymentService.Method paymentMethod, UUID approvalId, String reference,
            UUID idempotencyKey, Instant recordedAt, String status, String discrepancyCode) {}

    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;
    private final MeterPropertyVerifier propertyScope;
    private final TransactionTemplate transaction;

    public InvoicePaymentCollectionService(InvoiceRepository invoices, JdbcTemplate jdbc,
            MeterPropertyVerifier propertyScope, PlatformTransactionManager transactionManager) {
        this.invoices = invoices;
        this.jdbc = jdbc;
        this.propertyScope = propertyScope;
        transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Collection record(UUID invoiceId, ManualInvoicePaymentService.Request request, Authentication auth) {
        if (!BillingAccess.staffOperator(auth)) {
            throw error(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
        UUID staff = UUID.fromString(BillingAccess.user(auth));
        if (request == null || request.amount() == null || request.amount() <= 0 || request.paymentMethod() == null
                || request.reference() == null || request.reference().isBlank() || request.reference().length() > 100
                || request.idempotencyKey() == null) {
            throw error(HttpStatus.BAD_REQUEST, "INVALID_INVOICE_PAYMENT_COLLECTION");
        }
        String reference = request.reference().trim();

        // Resolve scope before acquiring the invoice write lock. The property must still match under that lock.
        String propertyId = jdbc.query("SELECT property_id FROM invoices WHERE id = ?",
                (row, index) -> row.getString("property_id"), invoiceId.toString()).stream()
                .findFirst().orElseThrow(InvoicePaymentCollectionService::missingInvoice);
        if (!propertyScope.assignedProperties().contains(propertyId)) {
            throw error(HttpStatus.FORBIDDEN, "STAFF_PROPERTY_FORBIDDEN");
        }
        return transaction.execute(status -> {
            Invoice invoice = invoices.findByIdForUpdate(invoiceId.toString())
                    .orElseThrow(InvoicePaymentCollectionService::missingInvoice);
            if (!propertyId.equals(invoice.getPropertyId())) {
                throw error(HttpStatus.FORBIDDEN, "STAFF_PROPERTY_FORBIDDEN");
            }
            Collection prior = byKey(request.idempotencyKey(), staff);
            if (prior == null) {
                String discrepancy = discrepancy(invoice, request, reference);
                // The invoice lock serializes retries on this invoice. The unique key also fences other invoices.
                jdbc.update("""
                        INSERT INTO invoice_payment_collections
                            (id, invoice_id, property_id, staff_user_id, amount, payment_method,
                             requested_approval_id, payment_reference, idempotency_key, discrepancy_code)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON DUPLICATE KEY UPDATE id = invoice_payment_collections.id
                        """, UUID.randomUUID().toString(), invoice.getId(), propertyId, staff.toString(),
                        request.amount(), request.paymentMethod().name(), Objects.toString(request.approvalId(), null),
                        reference, request.idempotencyKey().toString(), discrepancy);
                prior = byKey(request.idempotencyKey(), staff);
                if (prior == null) {
                    throw error(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED");
                }
            }
            if (!invoiceId.equals(prior.invoiceId())
                    || request.amount() != prior.amount() || request.paymentMethod() != prior.paymentMethod()
                    || !reference.equals(prior.reference()) || !Objects.equals(request.approvalId(), prior.approvalId())) {
                throw error(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED");
            }
            return prior;
        });
    }

    private String discrepancy(Invoice invoice, ManualInvoicePaymentService.Request request, String reference) {
        if (SettlementInvoiceFence.active(jdbc, invoice.getContractId())) return "CONTRACT_SETTLEMENT_IN_PROGRESS";
        long outstanding = invoice.getTotalAmount() - invoice.getPaidAmount();
        if (invoice.getStatus() == InvoiceStatus.PAID
                || (invoice.hasOutstandingPayment() && request.amount() > outstanding)) {
            return "PAYMENT_EXCEEDS_OUTSTANDING_AMOUNT";
        }
        if (!invoice.hasOutstandingPayment()) {
            return "INVOICE_NOT_PAYABLE";
        }
        if (InvoicePaymentReservationService.activeReservation(jdbc, invoice.getId()).isPresent()) {
            return "ONLINE_RESERVATION_ACTIVE";
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM payment_applications
                    WHERE invoice_id = ? AND source_type = 'MANUAL' AND manual_reference = ?)
                    OR EXISTS(SELECT 1 FROM manual_payment_reconciliation
                    WHERE invoice_id = ? AND payment_reference = ?)
                    OR EXISTS(SELECT 1 FROM invoice_payment_collections
                    WHERE invoice_id = ? AND payment_reference = ?)
                """, Boolean.class, invoice.getId(), reference, invoice.getId(), reference, invoice.getId(), reference))) {
            return "PAYMENT_REFERENCE_ALREADY_RECORDED";
        }
        if (request.approvalId() != null) {
            return PartialPaymentApprovalService.rejection(jdbc, request.approvalId(), invoice, request.amount());
        }
        return request.amount() < outstanding ? "PARTIAL_PAYMENT_APPROVAL_REQUIRED" : null;
    }

    private Collection byKey(UUID key, UUID staff) {
        return jdbc.query("SELECT * FROM invoice_payment_collections WHERE idempotency_key = ?",
                InvoicePaymentCollectionService::map, key.toString()).stream()
                .filter(collection -> staff.equals(collection.staffUserId())).findFirst().orElse(null);
    }

    private static Collection map(ResultSet row, int index) throws SQLException {
        String approvalId = row.getString("requested_approval_id");
        return new Collection(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("invoice_id")),
                UUID.fromString(row.getString("property_id")), UUID.fromString(row.getString("staff_user_id")),
                row.getLong("amount"), ManualInvoicePaymentService.Method.valueOf(row.getString("payment_method")),
                approvalId == null ? null : UUID.fromString(approvalId), row.getString("payment_reference"),
                UUID.fromString(row.getString("idempotency_key")),
                row.getObject("recorded_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                row.getString("status"), row.getString("discrepancy_code"));
    }

    private static ResponseStatusException missingInvoice() {
        return error(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND");
    }

    private static ResponseStatusException error(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }
}
