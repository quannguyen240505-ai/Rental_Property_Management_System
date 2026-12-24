package com.rental.billing.service;

import com.rental.billing.entity.Invoice;
import com.rental.billing.repository.InvoiceRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/** Cash custody handover for an existing STAFF collection; this service never writes the invoice ledger. */
@Service
public class InvoicePaymentCashHandoverService {
    public record Request(@NotBlank @Size(max = 100) String reference, @NotNull UUID idempotencyKey) {}
    public record ConfirmationRequest(@NotNull UUID idempotencyKey) {}
    public record Handover(UUID id, UUID collectionId, UUID invoiceId, UUID propertyId, UUID staffUserId,
            long amount, String collectionReference, String reference, UUID requestIdempotencyKey,
            Instant handedOverAt, String status, UUID confirmedBy, Instant confirmedAt,
            UUID confirmationIdempotencyKey) {}

    private record Receipt(UUID id, UUID invoiceId, UUID propertyId, UUID staffUserId, long amount,
            String paymentMethod, String reference) {}

    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;
    private final MeterPropertyVerifier staffPropertyScope;
    private final ManualPaymentOwnerScope ownerScope;
    private final TransactionTemplate transaction;

    public InvoicePaymentCashHandoverService(InvoiceRepository invoices, JdbcTemplate jdbc,
            MeterPropertyVerifier staffPropertyScope, ManualPaymentOwnerScope ownerScope,
            PlatformTransactionManager transactionManager) {
        this.invoices = invoices;
        this.jdbc = jdbc;
        this.staffPropertyScope = staffPropertyScope;
        this.ownerScope = ownerScope;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Handover request(UUID invoiceId, UUID collectionId, Request request, Authentication auth) {
        UUID staff = requireStaff(auth);
        if (invoiceId == null || collectionId == null || request == null || request.idempotencyKey() == null
                || request.reference() == null || request.reference().isBlank()
                || request.reference().trim().length() > 100) {
            throw error(HttpStatus.BAD_REQUEST, "INVALID_CASH_HANDOVER_REQUEST");
        }
        String reference = request.reference().trim();
        String propertyId = requireStaffProperty(invoiceId);

        try {
            return transaction.execute(status -> {
                Invoice invoice = lockInvoice(invoiceId);
                requireSameProperty(invoice, propertyId);
                Receipt receipt = lockReceipt(invoiceId, collectionId, staff);
                if (!"CASH".equals(receipt.paymentMethod())) {
                    throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_ONLY_CASH");
                }

                Handover prior = byRequestKey(request.idempotencyKey());
                if (prior != null) return matchRequest(prior, invoiceId, collectionId, staff, reference);

                jdbc.update("""
                        INSERT INTO invoice_payment_cash_handovers
                            (id, collection_id, invoice_id, property_id, staff_user_id, amount,
                             collection_reference, handover_reference, request_idempotency_key)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON DUPLICATE KEY UPDATE id = invoice_payment_cash_handovers.id
                        """, UUID.randomUUID().toString(), receipt.id().toString(), invoice.getId(),
                        receipt.propertyId().toString(), staff.toString(), receipt.amount(), receipt.reference(),
                        reference, request.idempotencyKey().toString());

                prior = byRequestKey(request.idempotencyKey());
                if (prior != null) return matchRequest(prior, invoiceId, collectionId, staff, reference);
                // A different request key cannot create a second handover for the same collection.
                throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_ALREADY_REQUESTED");
            });
        } catch (DuplicateKeyException duplicate) {
            // The global request key may race on another invoice. Return only an exact, authorized retry.
            Receipt receipt = readReceipt(invoiceId, collectionId, staff);
            if (!"CASH".equals(receipt.paymentMethod())) throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_ONLY_CASH");
            Handover prior = byRequestKey(request.idempotencyKey());
            if (prior != null) return matchRequest(prior, invoiceId, collectionId, staff, reference);
            throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_ALREADY_REQUESTED");
        }
    }

    public Handover get(UUID invoiceId, UUID collectionId, Authentication auth) {
        UUID actor = UUID.fromString(BillingAccess.user(auth));
        boolean owner = BillingAccess.role(auth, "OWNER");
        boolean staff = BillingAccess.role(auth, "STAFF");
        if (!owner && !staff) throw error(HttpStatus.FORBIDDEN, "FORBIDDEN");
        String propertyId = invoiceProperty(invoiceId);
        if (owner) {
            ownerScope.require(actor.toString(), propertyId);
        } else {
            requireAssigned(propertyId);
        }
        Handover handover = byCollection(invoiceId, collectionId);
        if (staff && !actor.equals(handover.staffUserId())) {
            throw missingHandover();
        }
        return handover;
    }

    public Handover confirm(UUID invoiceId, UUID collectionId, ConfirmationRequest request, Authentication auth) {
        UUID owner = UUID.fromString(BillingAccess.owner(auth));
        if (invoiceId == null || collectionId == null || request == null || request.idempotencyKey() == null) {
            throw error(HttpStatus.BAD_REQUEST, "INVALID_CASH_HANDOVER_CONFIRMATION");
        }
        String propertyId = invoiceProperty(invoiceId);
        ownerScope.require(owner.toString(), propertyId);

        try {
            return transaction.execute(status -> {
                Invoice invoice = lockInvoice(invoiceId);
                Handover handover = lockHandover(invoiceId, collectionId);
                if (owner.equals(handover.staffUserId())) {
                    throw error(HttpStatus.FORBIDDEN, "CASH_HANDOVER_SELF_CONFIRMATION_FORBIDDEN");
                }
                verifyReceiptSnapshot(handover);
                if ("CONFIRMED".equals(handover.status())) {
                    if (owner.equals(handover.confirmedBy())
                            && request.idempotencyKey().equals(handover.confirmationIdempotencyKey())) {
                        return handover;
                    }
                    throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_ALREADY_CONFIRMED");
                }
                if (!invoice.getId().equals(handover.invoiceId().toString())) {
                    throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_INVOICE_MISMATCH");
                }
                jdbc.update("""
                        UPDATE invoice_payment_cash_handovers
                        SET status = 'CONFIRMED', confirmed_by = ?, confirmed_at = UTC_TIMESTAMP(6),
                            confirmation_idempotency_key = ?
                        WHERE id = ? AND status = 'PENDING_OWNER_CONFIRMATION'
                        """, owner.toString(), request.idempotencyKey().toString(), handover.id().toString());
                return byCollection(invoiceId, collectionId);
            });
        } catch (DuplicateKeyException duplicate) {
            throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_CONFIRMATION_KEY_REUSED");
        }
    }

    private UUID requireStaff(Authentication auth) {
        String user = BillingAccess.user(auth);
        if (!BillingAccess.role(auth, "STAFF")) throw error(HttpStatus.FORBIDDEN, "FORBIDDEN");
        return UUID.fromString(user);
    }

    private String requireStaffProperty(UUID invoiceId) {
        String property = invoiceProperty(invoiceId);
        requireAssigned(property);
        return property;
    }

    private void requireAssigned(String propertyId) {
        if (!staffPropertyScope.assignedProperties().contains(propertyId)) {
            throw error(HttpStatus.FORBIDDEN, "STAFF_PROPERTY_FORBIDDEN");
        }
    }

    private String invoiceProperty(UUID invoiceId) {
        return jdbc.query("SELECT property_id FROM invoices WHERE id = ?", (row, index) -> row.getString(1),
                invoiceId.toString()).stream().findFirst().orElseThrow(InvoicePaymentCashHandoverService::missingInvoice);
    }

    private Invoice lockInvoice(UUID invoiceId) {
        return invoices.findByIdForUpdate(invoiceId.toString())
                .orElseThrow(InvoicePaymentCashHandoverService::missingInvoice);
    }

    private void requireSameProperty(Invoice invoice, String propertyId) {
        if (!propertyId.equals(invoice.getPropertyId())) throw error(HttpStatus.FORBIDDEN, "STAFF_PROPERTY_FORBIDDEN");
    }

    private Receipt lockReceipt(UUID invoiceId, UUID collectionId, UUID staff) {
        return jdbc.query("""
                SELECT id, invoice_id, property_id, staff_user_id, amount, payment_method, payment_reference
                FROM invoice_payment_collections WHERE id = ? AND invoice_id = ? FOR UPDATE
                """, InvoicePaymentCashHandoverService::mapReceipt, collectionId.toString(), invoiceId.toString())
                .stream().filter(receipt -> staff.equals(receipt.staffUserId())).findFirst()
                .orElseThrow(InvoicePaymentCashHandoverService::missingCollection);
    }

    private Receipt readReceipt(UUID invoiceId, UUID collectionId, UUID staff) {
        return jdbc.query("""
                SELECT id, invoice_id, property_id, staff_user_id, amount, payment_method, payment_reference
                FROM invoice_payment_collections WHERE id = ? AND invoice_id = ?
                """, InvoicePaymentCashHandoverService::mapReceipt, collectionId.toString(), invoiceId.toString())
                .stream().filter(receipt -> staff.equals(receipt.staffUserId())).findFirst()
                .orElseThrow(InvoicePaymentCashHandoverService::missingCollection);
    }

    private Handover lockHandover(UUID invoiceId, UUID collectionId) {
        return jdbc.query("""
                SELECT * FROM invoice_payment_cash_handovers
                WHERE invoice_id = ? AND collection_id = ? FOR UPDATE
                """, InvoicePaymentCashHandoverService::mapHandover, invoiceId.toString(), collectionId.toString())
                .stream().findFirst().orElseThrow(InvoicePaymentCashHandoverService::missingHandover);
    }

    private Handover byCollection(UUID invoiceId, UUID collectionId) {
        return jdbc.query("""
                SELECT * FROM invoice_payment_cash_handovers WHERE invoice_id = ? AND collection_id = ?
                """, InvoicePaymentCashHandoverService::mapHandover, invoiceId.toString(), collectionId.toString())
                .stream().findFirst().orElseThrow(InvoicePaymentCashHandoverService::missingHandover);
    }

    private Handover byRequestKey(UUID key) {
        return jdbc.query("SELECT * FROM invoice_payment_cash_handovers WHERE request_idempotency_key = ?",
                InvoicePaymentCashHandoverService::mapHandover, key.toString()).stream().findFirst().orElse(null);
    }

    private Handover matchRequest(Handover prior, UUID invoiceId, UUID collectionId, UUID staff, String reference) {
        if (!invoiceId.equals(prior.invoiceId()) || !collectionId.equals(prior.collectionId())
                || !staff.equals(prior.staffUserId()) || !reference.equals(prior.reference())) {
            throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_IDEMPOTENCY_KEY_REUSED");
        }
        return prior;
    }

    private void verifyReceiptSnapshot(Handover handover) {
        Receipt receipt = jdbc.query("""
                SELECT id, invoice_id, property_id, staff_user_id, amount, payment_method, payment_reference
                FROM invoice_payment_collections WHERE id = ? FOR UPDATE
                """, InvoicePaymentCashHandoverService::mapReceipt, handover.collectionId().toString())
                .stream().findFirst().orElseThrow(InvoicePaymentCashHandoverService::missingCollection);
        if (!"CASH".equals(receipt.paymentMethod()) || !receipt.invoiceId().equals(handover.invoiceId())
                || !receipt.propertyId().equals(handover.propertyId()) || !receipt.staffUserId().equals(handover.staffUserId())
                || receipt.amount() != handover.amount() || !receipt.reference().equals(handover.collectionReference())) {
            throw error(HttpStatus.CONFLICT, "CASH_HANDOVER_COLLECTION_MISMATCH");
        }
    }

    private static Receipt mapReceipt(ResultSet row, int index) throws SQLException {
        return new Receipt(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("invoice_id")),
                UUID.fromString(row.getString("property_id")), UUID.fromString(row.getString("staff_user_id")),
                row.getLong("amount"), row.getString("payment_method"), row.getString("payment_reference"));
    }

    private static Handover mapHandover(ResultSet row, int index) throws SQLException {
        String confirmedBy = row.getString("confirmed_by");
        LocalDateTime confirmedAt = row.getObject("confirmed_at", LocalDateTime.class);
        String confirmationKey = row.getString("confirmation_idempotency_key");
        return new Handover(UUID.fromString(row.getString("id")), UUID.fromString(row.getString("collection_id")),
                UUID.fromString(row.getString("invoice_id")), UUID.fromString(row.getString("property_id")),
                UUID.fromString(row.getString("staff_user_id")), row.getLong("amount"),
                row.getString("collection_reference"), row.getString("handover_reference"),
                UUID.fromString(row.getString("request_idempotency_key")),
                row.getObject("handed_over_at", LocalDateTime.class).toInstant(ZoneOffset.UTC), row.getString("status"),
                confirmedBy == null ? null : UUID.fromString(confirmedBy),
                confirmedAt == null ? null : confirmedAt.toInstant(ZoneOffset.UTC),
                confirmationKey == null ? null : UUID.fromString(confirmationKey));
    }

    private static ResponseStatusException missingInvoice() { return error(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND"); }
    private static ResponseStatusException missingCollection() { return error(HttpStatus.NOT_FOUND, "COLLECTION_NOT_FOUND"); }
    private static ResponseStatusException missingHandover() { return error(HttpStatus.NOT_FOUND, "CASH_HANDOVER_NOT_FOUND"); }
    private static ResponseStatusException error(HttpStatus status, String reason) {
        return new ResponseStatusException(status, reason);
    }
}
