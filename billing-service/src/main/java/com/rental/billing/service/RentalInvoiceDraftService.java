package com.rental.billing.service;

import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.entity.Invoice;
import com.rental.billing.entity.InvoiceLine;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.repository.InvoiceRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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

/** Prepares a non-issuable rental-period draft until closing utility charges can be certified. */
@Service
public class RentalInvoiceDraftService {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RentalBillingContextClient rental;
    private final PropertyPricingClient pricing;
    private final InvoiceService invoiceService;
    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public RentalInvoiceDraftService(RentalBillingContextClient rental, PropertyPricingClient pricing, InvoiceService invoiceService,
            InvoiceRepository invoices, JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.rental = rental;
        this.pricing = pricing;
        this.invoiceService = invoiceService;
        this.invoices = invoices;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public InvoiceResponse create(UUID contractId, UUID roomId, UUID propertyId, int periodNumber,
            UUID replacesInvoiceId, Authentication authentication) {
        return create(contractId, roomId, propertyId, periodNumber, replacesInvoiceId, Set.of(), authentication);
    }

    // Callers must obtain applicable codes from rental terms or business configuration.
    public InvoiceResponse create(UUID contractId, UUID roomId, UUID propertyId, int periodNumber,
            UUID replacesInvoiceId, Set<String> applicableFees, Authentication authentication) {
        String actor = BillingAccess.owner(authentication);
        var context = rental.fetch(contractId, roomId, propertyId, periodNumber, authentication);
        var rent = RentCalculator.calculate(context);
        var policy = pricing.atPeriodStart(context.propertyId(), context.periodStart(), authentication);
        var fees = prepareFees(context, rent, policy, applicableFees);
        long total = rent.amountVnd();
        try {
            for (var fee : fees) {
                total = Math.addExact(total, fee.amount());
            }
        } catch (ArithmeticException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "RENTAL_DRAFT_AMOUNT_OUT_OF_RANGE", ex);
        }
        var snapshotNode = (tools.jackson.databind.node.ObjectNode) JSON.valueToTree(context);
        snapshotNode.set("pricingPolicy", JSON.valueToTree(policy));
        snapshotNode.set("fees", JSON.valueToTree(fees));
        String snapshot = JSON.writeValueAsString(snapshotNode);
        long invoiceAmount = total;
        String contract = context.contractId().toString();

        // Both network calls complete before acquiring any Billing write locks.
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
                    context.tenantUserId().toString(), periodNumber, invoiceAmount, actor,
                    replacesInvoiceId == null ? null : replacesInvoiceId.toString());
            var lines = new ArrayList<InvoiceLine>();
            lines.add(new InvoiceLine(draft, InvoiceLineType.RENT, "Tiền thuê", BigDecimal.ONE, rent.amountVnd()));
            for (var fee : fees) {
                // Persist the rounded charge as a single line. Its unrounded basis is in the snapshot.
                lines.add(new InvoiceLine(draft, InvoiceLineType.valueOf(fee.item().lineType()),
                        fee.item().description(), BigDecimal.ONE, fee.amount()));
            }
            var result = invoiceService.persistDraft(draft, lines);
            jdbc.update("INSERT INTO billing_rental_context_snapshots (invoice_id, context_body) VALUES (?, ?)",
                    draft.getId(), snapshot);
            return result;
        });
    }

    private static List<FeeCharge> prepareFees(com.rental.billing.dto.ContractBillingContext context,
            RentCalculator.RentCharge rent, PropertyPricingClient.Policy policy, Set<String> applicableFees) {
        long personDays = context.occupants().stream().mapToLong(occupant ->
                ChronoUnit.DAYS.between(occupant.occupiedFrom(), occupant.occupiedToExclusive())).sum();

        var fees = new ArrayList<FeeCharge>();
        for (String code : applicableFees.stream().sorted().toList()) {
            var item = policy.items().stream().filter(price -> code.equals(price.chargeCode())).findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "APPLICABLE_FEE_PRICE_MISSING"));
            if (!("SERVICE_FEE".equals(item.lineType()) || "OTHER".equals(item.lineType()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "UNSUPPORTED_RENTAL_FEE");
            }
            long quantityNumerator = switch (item.unit()) {
                case "ROOM_MONTH" -> rent.billableDays();
                case "PERSON_MONTH" -> personDays;
                default -> throw new ResponseStatusException(HttpStatus.CONFLICT, "UNSUPPORTED_RENTAL_FEE_UNIT");
            };
            try {
                long amount = BigDecimal.valueOf(item.unitPrice()).multiply(BigDecimal.valueOf(quantityNumerator))
                        .divide(BigDecimal.valueOf(rent.fullPeriodDays()), 0, RoundingMode.HALF_UP).longValueExact();
                fees.add(new FeeCharge(item, quantityNumerator, rent.fullPeriodDays(), amount));
            } catch (ArithmeticException ex) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "RENTAL_DRAFT_AMOUNT_OUT_OF_RANGE", ex);
            }
        }
        return List.copyOf(fees);
    }

    private record FeeCharge(PropertyPricingClient.Item item, long quantityNumerator,
            long quantityDenominator, long amount) {}
}
