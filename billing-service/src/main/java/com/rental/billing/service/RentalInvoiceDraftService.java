package com.rental.billing.service;

import static com.rental.billing.service.RentalInvoiceSources.JSON;

import com.rental.billing.dto.ContractBillingContext;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.dto.RentalInvoicePeriod;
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

@Service
public class RentalInvoiceDraftService {

    private final RentalBillingContextClient rental;
    private final PropertyPricingClient pricing;
    private final InvoiceService invoiceService;
    private final InvoiceRepository invoices;
    private final JdbcTemplate jdbc;
    private final RentalInvoiceSources sources;
    private final TransactionTemplate transaction;

    public RentalInvoiceDraftService(RentalBillingContextClient rental, PropertyPricingClient pricing, InvoiceService invoiceService,
            InvoiceRepository invoices, JdbcTemplate jdbc, RentalInvoiceSources sources,
            PlatformTransactionManager transactionManager) {
        this.rental = rental;
        this.pricing = pricing;
        this.invoiceService = invoiceService;
        this.invoices = invoices;
        this.jdbc = jdbc;
        this.sources = sources;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public RentalInvoicePeriod period(UUID contractId, UUID roomId, UUID propertyId, int periodNumber,
            Authentication authentication) {
        var context = rental.fetch(contractId, roomId, propertyId, periodNumber, authentication);
        context = context.withApplicableFees(ApplicableFeeSet.validate(context));
        var history = invoices.findByContractIdAndRoomIdAndPropertyIdAndRentalPeriodNumberOrderByCreatedAtDesc(
                contractId.toString(), roomId.toString(), propertyId.toString(), periodNumber);
        return new RentalInvoicePeriod(context, invoiceService.responses(history));
    }

    public InvoiceResponse create(UUID contractId, UUID roomId, UUID propertyId, int periodNumber,
            UUID replacesInvoiceId, Authentication authentication) {
        return create(contractId, roomId, propertyId, periodNumber, replacesInvoiceId, null, authentication);
    }

    // A supplied request set is only an assertion against Rental-owned terms.
    public InvoiceResponse create(UUID contractId, UUID roomId, UUID propertyId, int periodNumber,
            UUID replacesInvoiceId, Set<String> applicableFees, Authentication authentication) {
        String actor = BillingAccess.owner(authentication);
        var context = rental.fetch(contractId, roomId, propertyId, periodNumber, authentication);
        var canonicalFees = ApplicableFeeSet.requireConfirmed(context);
        if (applicableFees != null && !applicableFees.equals(Set.copyOf(canonicalFees))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "APPLICABLE_FEES_MISMATCH");
        }
        var rent = RentCalculator.calculate(context);
        var policy = pricing.atPeriodStart(context.propertyId(), context.periodStart(), authentication);
        var fees = prepareFees(context, rent, policy, canonicalFees);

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

            var utilities = sources.charges(context, policy);
            long invoiceAmount = total(rent, fees, utilities);
            var snapshot = (tools.jackson.databind.node.ObjectNode) JSON.valueToTree(context);
            snapshot.set("applicableFees", JSON.valueToTree(canonicalFees));
            snapshot.set("pricingPolicy", JSON.valueToTree(policy));
            snapshot.set("fees", JSON.valueToTree(fees));
            snapshot.set("utilities", JSON.valueToTree(utilities));
            snapshot.put("utilityRevision", RentalInvoiceSources.utilityRevision(utilities));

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
            for (var utility : utilities) {
                var price = utility.item();
                lines.add(InvoiceLine.utilityCharge(draft, InvoiceLineType.valueOf(price.lineType()),
                        price.description(), utility.quantity(), price.unitPrice()));
            }
            var result = invoiceService.persistDraft(draft, lines);
            jdbc.update("INSERT INTO billing_rental_context_snapshots (invoice_id, context_body) VALUES (?, ?)",
                    draft.getId(), JSON.writeValueAsString(snapshot));
            return result;
        });
    }

    private static long total(RentCalculator.RentCharge rent, List<FeeCharge> fees,
            List<RentalUtilityCharges.Charge> utilities) {
        long amount = rent.amountVnd();
        try {
            for (var fee : fees) {
                amount = Math.addExact(amount, fee.amount());
            }
            for (var utility : utilities) {
                amount = Math.addExact(amount, utility.amount());
            }
            return amount;
        } catch (ArithmeticException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "RENTAL_DRAFT_AMOUNT_OUT_OF_RANGE", ex);
        }
    }

    private static List<FeeCharge> prepareFees(ContractBillingContext context,
            RentCalculator.RentCharge rent, PropertyPricingClient.Policy policy, List<String> applicableFees) {
        long personDays = context.occupants().stream().mapToLong(occupant ->
                ChronoUnit.DAYS.between(occupant.occupiedFrom(), occupant.occupiedToExclusive())).sum();

        var fees = new ArrayList<FeeCharge>();
        for (String code : applicableFees) {
            // Utility applicability remains isolated in the existing meter calculation.
            if (ApplicableFeeSet.isMeterUtility(code)) continue;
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
