package com.rental.billing.service;

import java.time.*;
import java.util.*;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.repository.*;

@Service
public class InvoiceAccountService {
    public record Page(List<InvoiceResponse> content,int page,int size,long totalElements,int totalPages) {}
    public record DebtSummary(long invoiceCount,long totalAmount,long paidAmount,long outstandingAmount,long overdueAmount) {}
    public record PaymentHistoryEntry(UUID id, long amount, String paymentMethod,
            String reference, LocalDateTime appliedAt) {}
    private final InvoiceRepository invoices;
    private final InvoiceLineRepository lines;
    private final JdbcTemplate jdbc;
    private final MeterPropertyVerifier property;
    public InvoiceAccountService(InvoiceRepository invoices,InvoiceLineRepository lines,JdbcTemplate jdbc, MeterPropertyVerifier property) {
        this.invoices=invoices;this.lines=lines;this.jdbc=jdbc;
        this.property = property;
    }
    @Transactional(readOnly=true)
    public Page mine(int page,int size,Authentication auth) {
        String tenant=BillingAccess.tenant(auth);
        if(page<0 || size<1 || size>100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"INVALID_PAGE");
        var found=invoices.findByTenantUserIdAndStatusNotInOrderByCreatedAtDescIdDesc(
                tenant, List.of(InvoiceStatus.DRAFT, InvoiceStatus.CANCELLED), PageRequest.of(page,size));
        return new Page(found.stream().map(i->InvoiceResponse.fromEntity(i,lines.findByInvoice_IdOrderByIdAsc(i.getId()))).toList(),
                page,size,found.getTotalElements(),found.getTotalPages());
    }
    @Transactional(readOnly=true)
    public List<PaymentHistoryEntry> paymentHistory(UUID invoiceId, Authentication auth) {
        BillingAccess.user(auth);
        var invoice = invoices.findById(invoiceId.toString())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "INVOICE_NOT_FOUND"));
        BillingAccess.requireInvoiceRead(invoice, auth, property);
        String referenceColumn = BillingAccess.role(auth, "OWNER") ? "manual_reference" : "NULL";
        return jdbc.query("""
                SELECT id, amount, CASE WHEN source_type IN ('PAYMENT_SERVICE','SETTLEMENT_DEPOSIT','SETTLEMENT_ADDITIONAL')
                    THEN source_type ELSE manual_method END AS manual_method, %s AS permitted_reference, applied_at
                FROM payment_applications
                WHERE invoice_id = ?
                ORDER BY applied_at DESC, id DESC
                """.formatted(referenceColumn),
                (row, index) -> new PaymentHistoryEntry(
                        UUID.fromString(row.getString("id")),
                        row.getBigDecimal("amount").longValueExact(),
                        row.getString("manual_method"), row.getString("permitted_reference"),
                        row.getObject("applied_at", LocalDateTime.class)), invoiceId.toString());
    }

    @Transactional(readOnly=true)
    public DebtSummary debts(Authentication auth,boolean mine) {
        String tenant = mine ? BillingAccess.tenant(auth) : null;
        boolean staff = !mine && BillingAccess.staffOperator(auth);
        List<Object> parameters = new ArrayList<>();
        parameters.add(Invoice.businessDate());
        String sql="""
            SELECT COUNT(*) AS invoice_count,COALESCE(SUM(total_amount),0) AS total_amount,
                COALESCE(SUM(paid_amount),0) AS paid_amount,COALESCE(SUM(total_amount-paid_amount),0) AS outstanding_amount,
                COALESCE(SUM(CASE WHEN due_date < ? THEN total_amount-paid_amount ELSE 0 END),0) AS overdue_amount
            FROM invoices WHERE status IN ('ISSUED','PARTIALLY_PAID','PAID','OVERDUE')
            """;
        if (mine) {
            sql += " AND tenant_user_id = ?";
            parameters.add(tenant);
        }
        if (staff) {
            var propertyIds = property.assignedProperties();
            if (propertyIds.isEmpty()) return new DebtSummary(0, 0, 0, 0, 0);
            sql += " AND property_id IN (" + String.join(",", Collections.nCopies(propertyIds.size(), "?")) + ")";
            parameters.addAll(propertyIds);
        }
        try {
            return jdbc.queryForObject(sql,(r,n)->new DebtSummary(r.getLong("invoice_count"),
                    r.getBigDecimal("total_amount").longValueExact(),r.getBigDecimal("paid_amount").longValueExact(),
                    r.getBigDecimal("outstanding_amount").longValueExact(),r.getBigDecimal("overdue_amount").longValueExact()),parameters.toArray());
        } catch(ArithmeticException ex) { throw new ResponseStatusException(HttpStatus.CONFLICT,"DEBT_SUMMARY_OVERFLOW"); }
    }
}
