package com.rental.billing.service;

import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceLine;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.repository.InvoiceRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Internal draft preparation until pricing and meter integration are ready. */
@Service
public class RentalInvoiceDraftService {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RentalBillingContextClient rental;
    private final InvoiceService invoiceService;
    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public RentalInvoiceDraftService(RentalBillingContextClient rental, InvoiceService invoiceService,
            InvoiceRepository invoices, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.rental = rental;
        this.invoiceService = invoiceService;
        this.invoices = invoices;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public InvoiceResponse create(UUID contractId, UUID roomId, UUID propertyId, int periodNumber,
            UUID replacesInvoiceId, Authentication authentication) {
        String actor = BillingAccess.owner(authentication);
        var context = rental.fetch(contractId, roomId, propertyId, periodNumber, authentication);
        long rent = RentCalculator.calculate(context).amountVnd();
        String snapshot = JSON.writeValueAsString(context);
        String contract = context.contractId().toString();

        // The network call completes before acquiring any Billing write locks.
        return transaction.execute(status -> {
            if (replacesInvoiceId != null) {
                invoiceService.verifyReplacementSource(replacesInvoiceId, contract,
                        source -> Integer.valueOf(periodNumber).equals(source.getRentalPeriodNumber()));
            }
            if (invoices.existsByContractIdAndRentalPeriodNumberAndStatusNot(contract, periodNumber, InvoiceStatus.CANCELLED)) {
                throw InvoiceService.duplicateInvoice();
            }
            if (replacesInvoiceId == null && invoices.existsByContractIdAndRentalPeriodNumber(contract, periodNumber)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "REPLACEMENT_SOURCE_REQUIRED");
            }

            var draft = Invoice.rentalDraft(context.propertyId().toString(), context.roomId().toString(), contract,
                    context.tenantUserId().toString(), periodNumber, rent, actor,
                    replacesInvoiceId == null ? null : replacesInvoiceId.toString());
            var line = new InvoiceLine(draft, InvoiceLineType.RENT, "Tiền thuê", BigDecimal.ONE, rent);
            var result = invoiceService.persistDraft(draft, List.of(line));
            jdbc.update("INSERT INTO billing_rental_context_snapshots (invoice_id, context_body) VALUES (?, ?)",
                    draft.getId(), snapshot);
            return result;
        });
    }
}
