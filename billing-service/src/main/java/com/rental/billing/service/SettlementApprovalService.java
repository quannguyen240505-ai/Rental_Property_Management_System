package com.rental.billing.service;

import com.rental.billing.service.RentalSettlementClient.ReceiptAllocation;
import com.rental.billing.service.SettlementApprovalStore.InvoiceBalance;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
public class SettlementApprovalService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public record ApprovalRequest(UUID checkoutId, UUID finalInvoiceId, Long expectedDraftVersion,
            String expectedPlanFingerprint, boolean deductionsNotAlreadyBilled) {}
    public record BlockedReceipt(UUID sourceReceiptId, long amount, String reason) {}
    public record Plan(UUID settlementId, UUID contractId, UUID checkoutId, UUID finalInvoiceId, long draftVersion,
            long depositBalanceVersion, long outstandingAmount, long deductionAmount, long eligibleDepositAmount,
            long debtOffsetAmount, long deductionOffsetAmount, long refundDueAmount, long additionalDueAmount,
            List<ReceiptAllocation> receipts, List<BlockedReceipt> blockedReceipts,
            List<InvoiceBalance> invoices, List<SettlementDraftService.Deduction> deductions) {}
    public record Preview(Plan plan, String planFingerprint, boolean approvalAllowed) {}
    record Amounts(long debtOffset, long deductionOffset, long refund, long additional) {}

    private final SettlementDraftStore drafts;
    private final SettlementApprovalStore store;
    private final RentalSettlementClient rental;
    private final PaymentSettlementClient payment;
    private final RentalBillingContextClient contexts;

    public SettlementApprovalService(SettlementDraftStore drafts, SettlementApprovalStore store,
            RentalSettlementClient rental, PaymentSettlementClient payment, RentalBillingContextClient contexts) {
        this.drafts = drafts; this.store = store; this.rental = rental; this.payment = payment; this.contexts = contexts;
    }

    public Preview preview(UUID checkoutId, UUID finalInvoiceId, Authentication actor) {
        BillingAccess.owner(actor);
        if (checkoutId == null || finalInvoiceId == null) throw SettlementDraftService.badRequest("FINAL_INVOICE_AND_CHECKOUT_REQUIRED");
        var draft = drafts.get(checkoutId);
        if (!"DRAFT".equals(draft.status())) throw SettlementDraftService.conflict("SETTLEMENT_NOT_DRAFT");
        var checkout = rental.checkout(draft.contractId());
        if (!checkoutId.equals(checkout.checkoutId()) || !draft.contractId().equals(checkout.contractId())
                || !draft.roomId().equals(checkout.roomId()) || !draft.propertyId().equals(checkout.propertyId())
                || !draft.tenantUserId().equals(checkout.tenantUserId()) || !draft.checkoutDate().toString().equals(checkout.checkoutDate())
                || !"ACTIVE".equals(checkout.contractStatus())) throw SettlementDraftService.conflict("CHECKOUT_CONTEXT_CHANGED");
        var invoiceRows = store.invoices(draft.contractId(), false);
        long outstanding = 0;
        for (var row : invoiceRows) {
            if (!draft.roomId().equals(row.roomId()) || !draft.propertyId().equals(row.propertyId())
                    || !draft.tenantUserId().equals(row.tenantUserId()) || row.total() < 0 || row.paid() < 0 || row.paid() > row.total())
                throw SettlementDraftService.conflict("SETTLEMENT_INVOICE_IDENTITY_OR_AMOUNT_INVALID");
            if ("DRAFT".equals(row.status())) throw SettlementDraftService.conflict("UNISSUED_INVOICE_REMAINS");
            if (!List.of("ISSUED", "PARTIALLY_PAID", "OVERDUE", "PAID").contains(row.status()))
                throw SettlementDraftService.conflict("INVALID_SETTLEMENT_INVOICE_STATUS");
            if ("PAID".equals(row.status()) && row.paid() != row.total()) throw SettlementDraftService.conflict("INVALID_PAID_INVOICE_BALANCE");
            outstanding = Math.addExact(outstanding, row.total() - row.paid());
        }
        var last = invoiceRows.stream().filter(i -> finalInvoiceId.equals(i.invoiceId())).findFirst()
                .orElseThrow(() -> SettlementDraftService.conflict("FINAL_INVOICE_NOT_FOUND"));
        if (last.periodNumber() == null || last.contextFingerprint() == null)
            throw SettlementDraftService.conflict("FINAL_RENTAL_PERIOD_INVOICE_REQUIRED");
        var context = contexts.fetch(draft.contractId(), draft.roomId(), draft.propertyId(), last.periodNumber(), actor);
        if (!draft.tenantUserId().equals(context.tenantUserId()) || !"ACTIVE".equals(context.contractStatus())
                || !last.contextFingerprint().equals(context.contextFingerprint()))
            throw SettlementDraftService.conflict("FINAL_INVOICE_CONTEXT_CHANGED");
        LocalDate cutoff = draft.checkoutDate().plusDays(Boolean.TRUE.equals(checkout.usedRoomOnCheckoutDate()) ? 1 : 0);
        if (cutoff.isAfter(context.endDate())) cutoff = context.endDate();
        if (!cutoff.equals(context.billableUntilExclusive()) || cutoff.isAfter(context.periodEndExclusive())
                || !context.periodStart().isBefore(cutoff)) throw SettlementDraftService.conflict("FINAL_INVOICE_CUTOFF_MISMATCH");
        if (invoiceRows.stream().anyMatch(i -> i.periodNumber() != null && i.periodNumber() > last.periodNumber()))
            throw SettlementDraftService.conflict("INVOICE_EXISTS_AFTER_CHECKOUT");
        // For the rental-period MVP, do not finalize if a preceding period has no issued invoice.
        // Historical monthly-only contracts need explicit reconciliation instead of guessing coverage.
        if (invoiceRows.stream().anyMatch(i -> i.periodNumber() == null))
            throw SettlementDraftService.conflict("LEGACY_INVOICE_RECONCILIATION_REQUIRED");
        long periods = invoiceRows.stream().map(InvoiceBalance::periodNumber).filter(Objects::nonNull).distinct().count();
        if (periods != last.periodNumber()) throw SettlementDraftService.conflict("RENTAL_INVOICE_PERIOD_COVERAGE_INCOMPLETE");

        var balance = rental.balance(draft.contractId());
        if (balance.heldAmount() != 0) throw SettlementDraftService.conflict("EXISTING_DEPOSIT_HOLD_REQUIRES_RECONCILIATION");
        var receipts = new ArrayList<ReceiptAllocation>();
        var blocked = new ArrayList<BlockedReceipt>();
        long eligible = 0;
        for (var receipt : balance.receipts().stream().sorted(Comparator.comparing(r -> r.sourceReceiptId().toString())).toList()) {
            if (receipt.remainingAmount() == 0) continue;
            var evidence = payment.deposit(receipt.sourceReceiptId());
            if (!receipt.sourceReceiptId().equals(evidence.sourceReceiptId()) || !draft.roomId().equals(evidence.roomId())
                    || !draft.propertyId().equals(evidence.propertyId()) || !checkout.tenantUserId().equals(evidence.customerId()) || !receipt.appliedAmount().equals(evidence.amount())
                    || (evidence.contractId() != null && !draft.contractId().equals(evidence.contractId())))
                throw SettlementDraftService.conflict("DEPOSIT_EVIDENCE_MISMATCH");
            if (!Boolean.TRUE.equals(evidence.eligible())) {
                blocked.add(new BlockedReceipt(receipt.sourceReceiptId(), receipt.remainingAmount(), evidence.reason()));
            } else {
                eligible = Math.addExact(eligible, receipt.remainingAmount());
                receipts.add(new ReceiptAllocation(receipt.sourceReceiptId(), receipt.remainingAmount()));
            }
        }
        long deductions = SettlementDraftService.total(draft.deductions());
        var amounts = allocate(outstanding, deductions, eligible);
        var plan = new Plan(draft.settlementId(), draft.contractId(), checkoutId, finalInvoiceId, draft.draftVersion(),
                balance.balanceVersion(), outstanding, deductions, eligible, amounts.debtOffset(), amounts.deductionOffset(),
                amounts.refund(), amounts.additional(), List.copyOf(receipts), List.copyOf(blocked),
                List.copyOf(invoiceRows), List.copyOf(draft.deductions()));
        return new Preview(plan, fingerprint(plan), blocked.isEmpty());
    }

    public Preview approve(ApprovalRequest request, Authentication actor) {
        String owner = BillingAccess.owner(actor);
        if (request == null || request.expectedDraftVersion() == null || request.expectedPlanFingerprint() == null)
            throw SettlementDraftService.badRequest("APPROVAL_PREVIEW_REQUIRED");
        var preview = preview(request.checkoutId(), request.finalInvoiceId(), actor);
        if (!preview.approvalAllowed()) throw SettlementDraftService.conflict("DEPOSIT_EVIDENCE_PENDING");
        if (preview.plan().draftVersion() != request.expectedDraftVersion()
                || !preview.planFingerprint().equals(request.expectedPlanFingerprint()))
            throw SettlementDraftService.conflict("SETTLEMENT_PREVIEW_CHANGED");
        if (preview.plan().deductionAmount() > 0 && !request.deductionsNotAlreadyBilled())
            throw SettlementDraftService.badRequest("DEDUCTION_DUPLICATION_CONFIRMATION_REQUIRED");
        return store.approve(preview, owner);
    }

    static Amounts allocate(long outstanding, long deductions, long eligible) {
        var projected = SettlementAmounts.estimate(outstanding, deductions, eligible);
        long debt = Math.min(outstanding, eligible);
        long deduction = Math.min(deductions, eligible - debt);
        return new Amounts(debt, deduction, projected.projectedRefundVnd(), projected.additionalCollectionVnd());
    }

    private static String fingerprint(Plan plan) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsString(plan).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
}