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
    public ManualInvoicePaymentService(InvoiceRepository invoices,InvoiceLineRepository lines,JdbcTemplate jdbc) {
        this.invoices=invoices;this.lines=lines;this.jdbc=jdbc;
    }
    @Transactional(readOnly=true)
    public InvoiceResponse findApplied(UUID invoiceId,UUID key,Authentication auth) {
        BillingAccess.owner(auth);
        var matches=jdbc.queryForList("SELECT invoice_id FROM payment_applications WHERE idempotency_key=? AND source_type='MANUAL'",key.toString());
        if(matches.isEmpty() || !invoiceId.toString().equals(matches.getFirst().get("invoice_id")))
            throw error(HttpStatus.NOT_FOUND,"MANUAL_PAYMENT_NOT_FOUND");
        var invoice=invoices.findById(invoiceId.toString()).orElseThrow(()->error(HttpStatus.NOT_FOUND,"INVOICE_NOT_FOUND"));
        return InvoiceResponse.fromEntity(invoice,lines.findByInvoice_IdOrderByIdAsc(invoice.getId()));
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public InvoiceResponse apply(UUID invoiceId,Request request,Authentication auth) {
        String owner=BillingAccess.owner(auth);
        if(request==null || request.amount()==null || request.amount()<=0 || request.paymentMethod()==null
                || request.reference()==null || request.reference().isBlank() || request.reference().trim().length()>100 || request.idempotencyKey()==null)
            throw error(HttpStatus.BAD_REQUEST,"INVALID_MANUAL_PAYMENT");
        String reference=request.reference().trim();
        var invoice=invoices.findByIdForUpdate(invoiceId.toString()).orElseThrow(()->error(HttpStatus.NOT_FOUND,"INVOICE_NOT_FOUND"));
        if (invoice.getStatus() == com.rental.billing.entity.InvoiceStatus.CANCELLED) {
            throw error(HttpStatus.CONFLICT, "INVOICE_NOT_PAYABLE");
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
        try { invoice.applyManualPayment(request.amount()); }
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
    private ResponseStatusException error(HttpStatus status,String reason){return new ResponseStatusException(status,reason);}
}
