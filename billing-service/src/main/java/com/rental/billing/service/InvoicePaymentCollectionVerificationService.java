package com.rental.billing.service;

import com.rental.billing.entity.Invoice;
import com.rental.billing.notification.FinanceNotifications;
import com.rental.billing.repository.InvoiceRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** OWNER review and ledger application for receipt evidence recorded by STAFF. */
@Service
public class InvoicePaymentCollectionVerificationService {
    public record VerificationRequest(UUID idempotencyKey) {}

    public record CollectionView(UUID id, UUID invoiceId, UUID propertyId, UUID staffUserId, long amount,
            ManualInvoicePaymentService.Method paymentMethod, UUID approvalId, String reference,
            UUID idempotencyKey, Instant recordedAt, String status, String discrepancyCode,
            String verificationDiscrepancyCode, UUID verifiedBy, Instant verifiedAt,
            UUID paymentApplicationId, UUID verificationIdempotencyKey) {}

    public record VerificationResult(UUID collectionId, UUID invoiceId, String status,
            UUID paymentApplicationId, String discrepancyCode, UUID verifiedBy, Instant verifiedAt,
            UUID idempotencyKey) {}

    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;
    private final ManualPaymentOwnerScope ownerScope;
    private final MeterPropertyVerifier staffPropertyScope;
    private final TransactionTemplate transaction;
    private final FinanceNotifications notifications;

    public InvoicePaymentCollectionVerificationService(InvoiceRepository invoices, JdbcTemplate jdbc,
            ManualPaymentOwnerScope ownerScope, MeterPropertyVerifier staffPropertyScope,
            PlatformTransactionManager transactionManager, FinanceNotifications notifications) {
        this.invoices = invoices;
        this.jdbc = jdbc;
        this.ownerScope = ownerScope;
        this.staffPropertyScope = staffPropertyScope;
        this.notifications = notifications;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public List<CollectionView> list(UUID invoiceId, Authentication auth) {
        String user = BillingAccess.user(auth);
        if (BillingAccess.role(auth, "OWNER")) {
            String property = invoiceProperty(invoiceId);
            ownerScope.require(user, property);
            return jdbc.query("SELECT * FROM invoice_payment_collections WHERE invoice_id = ? ORDER BY recorded_at, id",
                    InvoicePaymentCollectionVerificationService::map, invoiceId.toString());
        }
        if (!BillingAccess.role(auth, "STAFF")) throw error(HttpStatus.FORBIDDEN, "FORBIDDEN");
        String property = invoiceProperty(invoiceId);
        // Property assignment is resolved remotely before querying collections; fail closed on
        // missing bearer, Auth/Property outage, or a revoked assignment.
        if (!staffPropertyScope.assignedProperties().contains(property)) {
            throw error(HttpStatus.FORBIDDEN, "STAFF_PROPERTY_FORBIDDEN");
        }
        return jdbc.query("""
                SELECT * FROM invoice_payment_collections
                WHERE invoice_id = ? AND staff_user_id = ? ORDER BY recorded_at, id
                """, InvoicePaymentCollectionVerificationService::map, invoiceId.toString(), user);
    }

    private String invoiceProperty(UUID invoiceId) {
        return jdbc.query("SELECT property_id FROM invoices WHERE id = ?", (row, index) -> row.getString(1),
                invoiceId.toString()).stream().findFirst()
                .orElseThrow(InvoicePaymentCollectionVerificationService::missingInvoice);
    }

    public VerificationResult verify(UUID invoiceId, UUID collectionId, VerificationRequest request,
            Authentication auth) {
        String owner = authorizeInvoice(invoiceId, auth);
        if (request == null || request.idempotencyKey() == null) {
            throw error(HttpStatus.BAD_REQUEST, "INVALID_COLLECTION_VERIFICATION");
        }
        try {
            return transaction.execute(status -> verifyLocked(invoiceId, collectionId, request.idempotencyKey(), owner));
        } catch (DuplicateKeyException duplicate) {
            // A verification key can be claimed only once across all collections.
            throw error(HttpStatus.CONFLICT, "COLLECTION_VERIFICATION_KEY_REUSED");
        }
    }

    private VerificationResult verifyLocked(UUID invoiceId, UUID collectionId, UUID key, String owner) {
        Invoice invoice = invoices.findByIdForUpdate(invoiceId.toString())
                .orElseThrow(InvoicePaymentCollectionVerificationService::missingInvoice);
        CollectionView receipt = jdbc.query("""
                SELECT * FROM invoice_payment_collections WHERE id = ? AND invoice_id = ? FOR UPDATE
                """, InvoicePaymentCollectionVerificationService::map, collectionId.toString(), invoiceId.toString())
                .stream().findFirst().orElseThrow(InvoicePaymentCollectionVerificationService::missingCollection);
        if (owner.equals(receipt.staffUserId().toString())) {
            throw error(HttpStatus.FORBIDDEN, "COLLECTION_SELF_VERIFICATION_FORBIDDEN");
        }
        if (!"PENDING_OWNER_VERIFICATION".equals(receipt.status())) {
            if (key.equals(receipt.verificationIdempotencyKey()) && owner.equals(receipt.verifiedBy().toString())) {
                return result(receipt);
            }
            throw error(HttpStatus.CONFLICT, "COLLECTION_ALREADY_DECIDED");
        }

        String discrepancy = discrepancy(invoice, receipt);
        if (discrepancy != null) {
            int updated = jdbc.update("""
                    UPDATE invoice_payment_collections SET status = 'RECONCILIATION_REQUIRED',
                        verification_discrepancy_code = ?, verification_idempotency_key = ?,
                        verified_by = ?, verified_at = UTC_TIMESTAMP(6)
                    WHERE id = ? AND status = 'PENDING_OWNER_VERIFICATION'
                    """, discrepancy, key.toString(), owner, collectionId.toString());
            if (updated != 1) throw error(HttpStatus.CONFLICT, "COLLECTION_ALREADY_DECIDED");
            return result(loadCollection(invoiceId, collectionId));
        }

        // Only full settlement can currently be applied: V12 has recordedAt but no evidence of
        // actualReceivedAt, so a partial approval cannot be proven to predate receipt.
        invoice.applyPayment(receipt.amount());
        String applicationId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO payment_applications
                    (id, invoice_id, source_type, manual_reference, manual_method, amount,
                     idempotency_key, applied_by)
                VALUES (?, ?, 'MANUAL', ?, ?, ?, ?, ?)
                """, applicationId, invoiceId.toString(), receipt.reference(), receipt.paymentMethod().name(),
                receipt.amount(), "staff-collection:" + collectionId, owner);
        invoices.flush();
        if (invoice.getStatus() == com.rental.billing.entity.InvoiceStatus.PAID) {
            PaymentExtensionService.closeForPaidInvoice(jdbc, invoice.getId());
        }
        int updated = jdbc.update("""
                UPDATE invoice_payment_collections SET status = 'APPLIED', payment_application_id = ?,
                    verification_idempotency_key = ?, verified_by = ?, verified_at = UTC_TIMESTAMP(6)
                WHERE id = ? AND status = 'PENDING_OWNER_VERIFICATION'
                """, applicationId, key.toString(), owner, collectionId.toString());
        if (updated != 1) throw error(HttpStatus.CONFLICT, "COLLECTION_ALREADY_DECIDED");
        notifications.paymentApplied(invoice, "collection", collectionId);
        return result(loadCollection(invoiceId, collectionId));
    }

    private String discrepancy(Invoice invoice, CollectionView receipt) {
        if (SettlementInvoiceFence.active(jdbc, invoice.getContractId())) return "CONTRACT_SETTLEMENT_IN_PROGRESS";
        if (!invoice.hasOutstandingPayment()) return "INVOICE_ALREADY_SETTLED";
        long outstanding = invoice.getTotalAmount() - invoice.getPaidAmount();
        if (receipt.amount() > outstanding) return "PAYMENT_EXCEEDS_OUTSTANDING_AMOUNT";
        if (InvoicePaymentReservationService.activeReservation(jdbc, invoice.getId()).isPresent()) {
            return "ONLINE_RESERVATION_ACTIVE";
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM payment_applications
                        WHERE invoice_id = ? AND source_type = 'MANUAL' AND manual_reference = ?)
                    OR EXISTS(SELECT 1 FROM manual_payment_reconciliation
                        WHERE invoice_id = ? AND payment_reference = ?)
                    OR EXISTS(SELECT 1 FROM invoice_payment_collections
                        WHERE invoice_id = ? AND payment_reference = ? AND id <> ?)
                """, Boolean.class, invoice.getId(), receipt.reference(), invoice.getId(), receipt.reference(),
                invoice.getId(), receipt.reference(), receipt.id().toString()))) {
            return "PAYMENT_REFERENCE_ALREADY_RECORDED";
        }
        if (receipt.amount() < outstanding) return partialPaymentDiscrepancy(invoice, receipt);
        if (receipt.approvalId() != null) return "PARTIAL_PAYMENT_APPROVAL_NOT_APPLICABLE";
        return receipt.discrepancyCode();
    }

    private String partialPaymentDiscrepancy(Invoice invoice, CollectionView receipt) {
        if (receipt.approvalId() == null) return "PARTIAL_PAYMENT_APPROVAL_REQUIRED";
        var approvals = jdbc.query("""
                SELECT p.invoice_id, p.property_id, p.amount, p.approved_at, p.approved_by, a.id AS application_id
                FROM partial_payment_approvals p
                LEFT JOIN payment_applications a ON a.partial_approval_id = p.id
                WHERE p.id = ?
                """, (row, index) -> new ApprovalState(row.getString("invoice_id"), row.getString("property_id"),
                row.getLong("amount"), row.getObject("approved_at", LocalDateTime.class),
                row.getString("approved_by"), row.getString("application_id")), receipt.approvalId().toString());
        if (approvals.isEmpty()) return "PARTIAL_PAYMENT_APPROVAL_NOT_MATCHED";
        ApprovalState approval = approvals.getFirst();
        if (!invoice.getId().equals(approval.invoiceId()) || !invoice.getPropertyId().equals(approval.propertyId())) {
            return "PARTIAL_PAYMENT_APPROVAL_NOT_MATCHED";
        }
        if (approval.amount() != receipt.amount()) return "PARTIAL_PAYMENT_APPROVAL_AMOUNT_MISMATCH";
        if (approval.approvedAt().toInstant(ZoneOffset.UTC).isAfter(receipt.recordedAt())) {
            return "APPROVAL_CREATED_AFTER_COLLECTION";
        }
        if (approval.applicationId() != null) return "PARTIAL_PAYMENT_APPROVAL_ALREADY_USED";
        return "ACTUAL_RECEIPT_TIME_UNPROVEN";
    }

    private String authorizeInvoice(UUID invoiceId, Authentication auth) {
        String owner = BillingAccess.owner(auth);
        String property = jdbc.query("SELECT property_id FROM invoices WHERE id = ?",
                (row, index) -> row.getString(1), invoiceId.toString()).stream().findFirst()
                .orElseThrow(InvoicePaymentCollectionVerificationService::missingInvoice);
        ownerScope.require(owner, property);
        return owner;
    }

    private static CollectionView map(ResultSet row, int index) throws SQLException {
        String approval = row.getString("requested_approval_id");
        String application = row.getString("payment_application_id");
        String verifier = row.getString("verified_by");
        LocalDateTime verifiedAt = row.getObject("verified_at", LocalDateTime.class);
        return new CollectionView(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("invoice_id")),
                UUID.fromString(row.getString("property_id")), UUID.fromString(row.getString("staff_user_id")),
                row.getLong("amount"), ManualInvoicePaymentService.Method.valueOf(row.getString("payment_method")),
                approval == null ? null : UUID.fromString(approval), row.getString("payment_reference"),
                UUID.fromString(row.getString("idempotency_key")),
                row.getObject("recorded_at", LocalDateTime.class).toInstant(ZoneOffset.UTC), row.getString("status"),
                row.getString("discrepancy_code"), row.getString("verification_discrepancy_code"),
                verifier == null ? null : UUID.fromString(verifier), verifiedAt == null ? null : verifiedAt.toInstant(ZoneOffset.UTC),
                application == null ? null : UUID.fromString(application),
                row.getString("verification_idempotency_key") == null ? null
                        : UUID.fromString(row.getString("verification_idempotency_key")));
    }

    private CollectionView loadCollection(UUID invoiceId, UUID collectionId) {
        return jdbc.query("SELECT * FROM invoice_payment_collections WHERE id = ? AND invoice_id = ?",
                InvoicePaymentCollectionVerificationService::map, collectionId.toString(), invoiceId.toString())
                .stream().findFirst().orElseThrow(InvoicePaymentCollectionVerificationService::missingCollection);
    }

    private static VerificationResult result(CollectionView receipt) {
        String discrepancy = receipt.verificationDiscrepancyCode();
        return new VerificationResult(receipt.id(), receipt.invoiceId(), receipt.status(), receipt.paymentApplicationId(),
                discrepancy, receipt.verifiedBy(), receipt.verifiedAt(), receipt.verificationIdempotencyKey());
    }

    private static ResponseStatusException missingInvoice() { return error(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND"); }
    private static ResponseStatusException missingCollection() { return error(HttpStatus.NOT_FOUND, "COLLECTION_NOT_FOUND"); }
    private static ResponseStatusException error(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }
    private record ApprovalState(String invoiceId, String propertyId, long amount, LocalDateTime approvedAt,
            String approvedBy, String applicationId) {}
}
