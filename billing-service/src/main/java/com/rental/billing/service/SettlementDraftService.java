package com.rental.billing.service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Non-executable checkout snapshot. Rental's available balance is not verified Payment evidence. */
@Service
public class SettlementDraftService {
    public record Deduction(String description, String evidenceReference, Long amount) {}
    public record Request(UUID contractId, UUID checkoutId, Long expectedDraftVersion,
            List<Deduction> deductions) {}
    public record Snapshot(UUID contractId, UUID checkoutId, UUID roomId, UUID propertyId,
            UUID tenantUserId, LocalDate checkoutDate, String ownerUserId, long balanceVersion,
            long recordedOutstandingAmount, long rentalAvailableAmount, long pendingDeductionAmount,
            List<Deduction> deductions) {}
    public record Draft(UUID settlementId, UUID contractId, UUID checkoutId, UUID roomId,
            UUID propertyId, UUID tenantUserId, LocalDate checkoutDate, String status,
            long draftVersion, long depositBalanceVersion, long recordedOutstandingAmount,
            long rentalAvailableAmount, long pendingDeductionAmount, List<Deduction> deductions,
            String readiness) {}

    private final RentalSettlementClient rental;
    private final SettlementPreparationService preparation;
    private final SettlementDraftStore store;

    public SettlementDraftService(RentalSettlementClient rental, SettlementPreparationService preparation,
            SettlementDraftStore store) {
        this.rental = rental;
        this.preparation = preparation;
        this.store = store;
    }

    public Draft save(Request request, Authentication actor) {
        String owner = BillingAccess.owner(actor);
        if (request == null || request.contractId() == null || request.checkoutId() == null
                || (request.expectedDraftVersion() != null && request.expectedDraftVersion() < 1)) {
            throw badRequest("INVALID_SETTLEMENT_DRAFT_REQUEST");
        }
        List<Deduction> deductions = normalizeDeductions(request.deductions());
        long deductionTotal = total(deductions);
        var checkout = rental.checkout(request.contractId());
        if (!request.contractId().equals(checkout.contractId())
                || !request.checkoutId().equals(checkout.checkoutId())
                || !"ACTIVE".equals(checkout.contractStatus())) {
            throw conflict("CHECKOUT_NOT_ACTIVE_OR_MISMATCHED");
        }
        var balance = rental.balance(request.contractId());
        var prepared = preparation.prepare(request.contractId(), actor);
        // These are informational snapshots; final charges and eligible deposits are not asserted here.
        var snapshot = new Snapshot(checkout.contractId(), checkout.checkoutId(), checkout.roomId(),
                checkout.propertyId(), checkout.tenantUserId(), LocalDate.parse(checkout.checkoutDate()),
                owner, balance.balanceVersion(), prepared.recordedOutstandingVnd(), balance.availableAmount(),
                deductionTotal, deductions);
        return store.save(snapshot, request.expectedDraftVersion());
    }

    public Draft get(UUID checkoutId, Authentication actor) {
        BillingAccess.owner(actor);
        if (checkoutId == null) throw badRequest("CHECKOUT_ID_REQUIRED");
        return store.get(checkoutId);
    }

    static List<Deduction> normalizeDeductions(List<Deduction> input) {
        if (input == null) return List.of();
        if (input.size() > 50) throw badRequest("TOO_MANY_SETTLEMENT_DEDUCTIONS");
        var result = new ArrayList<Deduction>();
        var references = new HashSet<String>();
        for (var item : input) {
            if (item == null || item.amount() == null || item.amount() <= 0) {
                throw badRequest("INVALID_SETTLEMENT_DEDUCTION");
            }
            String description = text(item.description());
            String reference = text(item.evidenceReference());
            if (!references.add(reference.toLowerCase(Locale.ROOT))) {
                throw badRequest("DUPLICATE_DEDUCTION_EVIDENCE");
            }
            result.add(new Deduction(description, reference, item.amount()));
        }
        return List.copyOf(result);
    }

    static long total(List<Deduction> deductions) {
        try {
            return deductions.stream().mapToLong(Deduction::amount).reduce(0L, Math::addExact);
        } catch (ArithmeticException ex) {
            throw badRequest("SETTLEMENT_DEDUCTION_OVERFLOW");
        }
    }

    private static String text(String value) {
        if (value == null || value.isBlank() || value.trim().length() > 255) {
            throw badRequest("DEDUCTION_DESCRIPTION_AND_EVIDENCE_REQUIRED");
        }
        return value.trim();
    }

    static ResponseStatusException conflict(String code) {
        return new ResponseStatusException(HttpStatus.CONFLICT, code);
    }
    static ResponseStatusException badRequest(String code) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, code);
    }
}
