package com.rental.billing.service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Start/recover only. Ledger and refund activation are deliberately not performed here. */
@Service
public class SettlementExecutionService {
    private final SettlementExecutionStore store;
    private final RentalSettlementClient rental;
    private final PaymentSettlementClient payment;
    private final boolean enabled;

    public SettlementExecutionService(SettlementExecutionStore store, RentalSettlementClient rental,
            PaymentSettlementClient payment, @Value("${billing.settlement.execution-enabled:false}") boolean enabled) {
        this.store = store; this.rental = rental; this.payment = payment; this.enabled = enabled;
    }

    public SettlementExecutionStore.State read(UUID id, Authentication actor) {
        BillingAccess.owner(actor);
        return store.read(id);
    }

    public SettlementExecutionStore.State start(UUID id, Authentication actor) {
        BillingAccess.owner(actor);
        if (!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SETTLEMENT_EXECUTION_DISABLED");
        var state = store.read(id);
        if (state.execution() == null) {
            if (!"APPROVED".equals(state.status())) throw conflict("SETTLEMENT_NOT_APPROVED");
            revalidate(state.plan());
            state = store.begin(state.plan());
        }
        if (!"PROCESSING".equals(state.status()) || state.execution() == null) throw conflict("SETTLEMENT_NOT_PROCESSING");
        var execution = state.execution();
        if ("NO_DEPOSIT".equals(execution.stage()) || "HELD".equals(execution.stage())) return state;
        if (!"HOLD_PENDING".equals(execution.stage())) throw conflict("INVALID_SETTLEMENT_EXECUTION_STAGE");
        // An uncertain result leaves HOLD_PENDING. Never generate another operationId or release on timeout.
        // Rental's canonical request replay returns the original ACK even if its balance version has advanced.
        var ack = rental.hold(state.plan().contractId(), id, holdRequest(state));
        validateHoldAck(state, ack);
        return store.recordHold(id, ack);
    }

    private void revalidate(SettlementApprovalService.Plan plan) {
        if (!plan.blockedReceipts().isEmpty()) throw conflict("DEPOSIT_EVIDENCE_PENDING");
        var checkout = rental.checkout(plan.contractId());
        if (!plan.checkoutId().equals(checkout.checkoutId()) || !plan.contractId().equals(checkout.contractId())
                || !"ACTIVE".equals(checkout.contractStatus()) || plan.invoices().isEmpty()
                || plan.invoices().stream().anyMatch(i -> !i.roomId().equals(checkout.roomId())
                    || !i.propertyId().equals(checkout.propertyId()) || !i.tenantUserId().equals(checkout.tenantUserId())))
            throw conflict("CHECKOUT_CONTEXT_CHANGED");
        var balance = rental.balance(plan.contractId());
        if (!plan.contractId().equals(balance.contractId()) || balance.balanceVersion() != plan.depositBalanceVersion()
                || balance.heldAmount() != 0 || balance.availableAmount() != plan.eligibleDepositAmount())
            throw conflict("DEPOSIT_BALANCE_CHANGED");
        Map<UUID, Long> approved = new HashMap<>();
        long sum = 0;
        for (var receipt : plan.receipts()) {
            if (receipt.amount() <= 0 || approved.put(receipt.sourceReceiptId(), receipt.amount()) != null)
                throw conflict("INVALID_APPROVED_RECEIPTS");
            sum = Math.addExact(sum, receipt.amount());
        }
        if (sum != plan.eligibleDepositAmount()) throw conflict("INVALID_APPROVED_RECEIPTS");
        for (var receipt : balance.receipts()) {
            if (receipt.remainingAmount() == 0) continue;
            if (!receipt.remainingAmount().equals(approved.remove(receipt.sourceReceiptId())))
                throw conflict("DEPOSIT_RECEIPT_CHANGED");
            var evidence = payment.deposit(receipt.sourceReceiptId());
            if (!Boolean.TRUE.equals(evidence.eligible()) || !"OWNER_VERIFIED".equals(evidence.status())
                    || !receipt.sourceReceiptId().equals(evidence.sourceReceiptId())
                    || !receipt.appliedAmount().equals(evidence.amount()) || !checkout.roomId().equals(evidence.roomId())
                    || !checkout.propertyId().equals(evidence.propertyId()) || !checkout.tenantUserId().equals(evidence.customerId())
                    || (evidence.contractId() != null && !plan.contractId().equals(evidence.contractId())))
                throw conflict("DEPOSIT_EVIDENCE_CHANGED");
        }
        if (!approved.isEmpty()) throw conflict("DEPOSIT_RECEIPT_CHANGED");
    }

    static RentalSettlementClient.HoldRequest holdRequest(SettlementExecutionStore.State state) {
        var e = state.execution(); var p = state.plan();
        if (e == null || e.holdAmount() <= 0 || e.holdAmount() != p.eligibleDepositAmount()
                || e.holdExpectedVersion() != p.depositBalanceVersion()) throw conflict("INVALID_HOLD_INTENT");
        return new RentalSettlementClient.HoldRequest(e.holdOperationId(), p.checkoutId(), e.holdExpectedVersion(),
                e.holdAmount(), List.copyOf(p.receipts()));
    }

    static void validateHoldAck(SettlementExecutionStore.State state, RentalSettlementClient.Ack ack) {
        var e = state.execution(); var p = state.plan();
        if (ack == null || ack.ackId() == null || ack.committedAt() == null || ack.committedAt().isBlank()
                || !p.contractId().equals(ack.contractId()) || !p.settlementId().equals(ack.settlementId())
                || !e.holdOperationId().equals(ack.operationId()) || !"HELD".equals(ack.status())
                || ack.amount() == null || ack.amount() != e.holdAmount()) throw conflict("INVALID_HOLD_ACK");
    }
    private static ResponseStatusException conflict(String reason) { return SettlementDraftService.conflict(reason); }
}