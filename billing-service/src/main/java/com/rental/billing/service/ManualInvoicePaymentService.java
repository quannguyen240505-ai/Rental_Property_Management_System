package com.rental.billing.service;

import java.util.*;
import jakarta.validation.constraints.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.repository.*;

@Service
public class ManualInvoicePaymentService {
    public enum Method { CASH, BANK_TRANSFER }
    public record Request(@NotNull @Positive Long amount,@NotNull Method paymentMethod,
            @NotBlank @Size(max=100) String reference,@NotNull UUID idempotencyKey) {}
    private final InvoiceRepository invoices;
    private final InvoiceLineRepository lines;
    private final JdbcTemplate jdbc;
    private final ManualPaymentOwnerScope scope;
    public ManualInvoicePaymentService(InvoiceRepository invoices,InvoiceLineRepository lines,JdbcTemplate jdbc,
                                       ManualPaymentOwnerScope scope) {
        this.invoices=invoices;this.lines=lines;this.jdbc=jdbc;
        this.scope = scope;
    }
    @Transactional(readOnly=true)
    public InvoiceResponse findApplied(UUID invoiceId,UUID key,Authentication auth) {
        String owner = BillingAccess.owner(auth);
        var invoice=invoices.findById(invoiceId.toString()).orElseThrow(()->error(HttpStatus.NOT_FOUND,"INVOICE_NOT_FOUND"));
        scope.require(owner, invoice.getPropertyId());
        var matches=jdbc.queryForList("SELECT invoice_id FROM payment_applications WHERE idempotency_key=? AND source_type='MANUAL'",key.toString());
        if (matches.isEmpty() && !jdbc.queryForList("""
                SELECT invoice_id FROM manual_payment_reconciliation
                WHERE idempotency_key = ? AND invoice_id = ? AND reported_by = ?
                """, key.toString(), invoiceId.toString(), owner).isEmpty()) {
            throw error(HttpStatus.CONFLICT, "MANUAL_PAYMENT_RECONCILIATION_REQUIRED");
        }
        if(matches.isEmpty() || !invoiceId.toString().equals(matches.getFirst().get("invoice_id")))
            throw error(HttpStatus.NOT_FOUND,"MANUAL_PAYMENT_NOT_FOUND");
        return InvoiceResponse.fromEntity(invoice,lines.findByInvoice_IdOrderByIdAsc(invoice.getId()));
    }
    @Transactional(isolation=Isolation.READ_COMMITTED, noRollbackFor=RecordedReconciliation.class)
    public InvoiceResponse apply(UUID invoiceId,Request request,Authentication auth) {
        String owner=BillingAccess.owner(auth);
        if(request==null || request.amount()==null || request.amount()<=0 || request.paymentMethod()==null
                || request.reference()==null || request.reference().isBlank() || request.reference().trim().length()>100 || request.idempotencyKey()==null)
            throw error(HttpStatus.BAD_REQUEST,"INVALID_MANUAL_PAYMENT");
        String reference=request.reference().trim();
        var invoice=invoices.findByIdForUpdate(invoiceId.toString()).orElseThrow(()->error(HttpStatus.NOT_FOUND,"INVOICE_NOT_FOUND"));
        scope.require(owner, invoice.getPropertyId());
        String invoiceKey = invoice.getId();
        // Serialize a manual key across both outcome tables, even for different invoices.
        jdbc.update("""
                INSERT INTO manual_payment_request_keys(idempotency_key, invoice_id) VALUES (?, ?)
                ON DUPLICATE KEY UPDATE idempotency_key = idempotency_key
                """, request.idempotencyKey().toString(), invoiceKey);
        String claimedInvoice = jdbc.queryForObject("""
                SELECT invoice_id FROM manual_payment_request_keys WHERE idempotency_key = ?
                """, String.class, request.idempotencyKey().toString());
        if (!invoiceKey.equals(claimedInvoice)) {
            throw error(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED");
        }
        var previous=jdbc.queryForList("SELECT invoice_id,amount,manual_method,manual_reference,applied_by FROM payment_applications WHERE idempotency_key=?",
                request.idempotencyKey().toString());
        if(!previous.isEmpty()) {
            var row=previous.getFirst();
            if(!invoiceId.toString().equals(row.get("invoice_id")) || request.amount()!=((Number)row.get("amount")).longValue()
                    || !request.paymentMethod().name().equals(row.get("manual_method")) || !reference.equals(row.get("manual_reference"))
                    || !owner.equals(row.get("applied_by"))) throw error(HttpStatus.CONFLICT,"IDEMPOTENCY_KEY_REUSED");
            return InvoiceResponse.fromEntity(invoice,lines.findByInvoice_IdOrderByIdAsc(invoice.getId()));
        }
        var pending = jdbc.queryForList("""
                SELECT invoice_id,amount,payment_method,payment_reference,reported_by
                FROM manual_payment_reconciliation WHERE idempotency_key = ?
                    OR (invoice_id = ? AND payment_reference = ?)
                ORDER BY (idempotency_key = ?) DESC
                """, request.idempotencyKey().toString(), invoiceKey, reference, request.idempotencyKey().toString());
        if (!pending.isEmpty()) {
            var row = pending.getFirst();
            if (!invoiceKey.equals(row.get("invoice_id")) || request.amount() != ((Number) row.get("amount")).longValue()
                    || !request.paymentMethod().name().equals(row.get("payment_method"))
                    || !reference.equals(row.get("payment_reference")) || !owner.equals(row.get("reported_by"))) {
                throw error(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED");
            }
            throw error(HttpStatus.CONFLICT, "MANUAL_PAYMENT_RECONCILIATION_REQUIRED");
        }
        if (!jdbc.queryForList("""
                SELECT id FROM payment_applications
                WHERE invoice_id = ? AND source_type = 'MANUAL' AND manual_reference = ?
                """, invoiceKey, reference).isEmpty()) {
            throw error(HttpStatus.CONFLICT, "MANUAL_PAYMENT_ALREADY_RECORDED");
        }
        var reservation = InvoicePaymentReservationService.activeReservation(jdbc, invoiceKey);
        if (reservation.isPresent()) {
            recordReconciliation(invoiceId, request, owner, reference, reservation.get(), "ONLINE_RESERVATION_ACTIVE");
        }
        if (invoice.getStatus() == com.rental.billing.entity.InvoiceStatus.PAID
                || (invoice.hasOutstandingPayment()
                    && request.amount() > invoice.getTotalAmount() - invoice.getPaidAmount())) {
            recordReconciliation(invoiceId, request, owner, reference, null, "PAYMENT_EXCEEDS_OUTSTANDING_AMOUNT");
        }
        if (!invoice.hasOutstandingPayment()) {
            recordReconciliation(invoiceId, request, owner, reference, null, "INVOICE_NOT_PAYABLE");
        }
        if (request.amount() < invoice.getTotalAmount() - invoice.getPaidAmount()) {
            // Until a trusted approval workflow exists, keep the receipt without applying it.
            recordReconciliation(invoiceId, request, owner, reference, null, "PARTIAL_PAYMENT_APPROVAL_REQUIRED");
        }
        try { invoice.applyPayment(request.amount()); }
        catch(IllegalArgumentException | IllegalStateException ex) { throw error(HttpStatus.CONFLICT,ex.getMessage()); }
        try {
            jdbc.update("""
                INSERT INTO payment_applications(id,invoice_id,source_type,manual_reference,manual_method,amount,idempotency_key,applied_by)
                VALUES (?,?,'MANUAL',?,?,?,?,?)
                """,UUID.randomUUID().toString(),invoiceId.toString(),reference,request.paymentMethod().name(),
                    request.amount(),request.idempotencyKey().toString(),owner);
            invoices.flush();
            if (invoice.getStatus() == com.rental.billing.entity.InvoiceStatus.PAID) {
                PaymentExtensionService.closeForPaidInvoice(jdbc, invoice.getId());
            }
        } catch(DuplicateKeyException ex) { throw error(HttpStatus.CONFLICT,"MANUAL_PAYMENT_ALREADY_RECORDED"); }
        return InvoiceResponse.fromEntity(invoice,lines.findByInvoice_IdOrderByIdAsc(invoice.getId()));
    }
    private void recordReconciliation(UUID invoiceId, Request request, String owner, String reference,
                                      String reservation, String reason) {
        try {
            jdbc.update("""
                    INSERT INTO manual_payment_reconciliation
                        (idempotency_key, invoice_id, reported_by, amount, payment_method, payment_reference,
                         reservation_id, reason)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, request.idempotencyKey().toString(), invoiceId.toString(), owner, request.amount(),
                    request.paymentMethod().name(), reference, reservation, reason);
        } catch (DuplicateKeyException ex) {
            throw error(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED");
        }
        // This branch has only saved evidence. Commit it while reporting the ledger conflict.
        throw new RecordedReconciliation("MANUAL_PAYMENT_RECONCILIATION_REQUIRED");
    }

    private static final class RecordedReconciliation extends ResponseStatusException {
        private RecordedReconciliation(String reason) {
            super(HttpStatus.CONFLICT, reason);
        }
    }

    private ResponseStatusException error(HttpStatus status,String reason){return new ResponseStatusException(status,reason);}
}
