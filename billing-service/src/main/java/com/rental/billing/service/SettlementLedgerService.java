package com.rental.billing.service;

import java.util.List;
import java.util.HashSet;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SettlementLedgerService {
    private final SettlementLedgerStore ledger;
    private final SettlementExecutionStore executions;
    private final RentalSettlementClient rental;
    private final PaymentSettlementClient payment;
    private final boolean enabled;
    public record Progress(SettlementLedgerStore.Verification billing,PaymentSettlementClient.Verification payment) {}
    public SettlementLedgerService(SettlementLedgerStore ledger,SettlementExecutionStore executions,
            RentalSettlementClient rental,PaymentSettlementClient payment,
            @Value("${billing.settlement.ledger-enabled:false}") boolean enabled) {
        this.ledger=ledger;this.executions=executions;this.rental=rental;this.payment=payment;this.enabled=enabled;
    }
    public SettlementLedgerStore.Verification read(UUID id,Authentication actor) {
        BillingAccess.owner(actor);return ledger.verification(id);
    }

    public Progress readProgress(UUID id, Authentication actor) {
        var billing = read(id, actor);
        if (!billing.ledgerFinalized()) return new Progress(billing, null);
        PaymentSettlementClient.Verification proof;
        try {
            proof = payment.verification(id);
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() == 404) return new Progress(billing, null);
            throw ex;
        }
        if (proof == null || !id.equals(proof.settlementId())
                || !billing.checkoutId().equals(proof.checkoutId())
                || !billing.contractId().equals(proof.contractId())) {
            throw conflict("PAYMENT_VERIFICATION_INVALID");
        }
        return new Progress(billing, proof);
    }
    public Progress advance(UUID id,Authentication actor) {
        String owner=BillingAccess.owner(actor);
        if(!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"SETTLEMENT_LEDGER_DISABLED");
        var state=executions.read(id);var p=state.plan();var e=state.execution();
        if(!"PROCESSING".equals(state.status())||e==null||!List.of("HELD","NO_DEPOSIT").contains(e.stage())) throw conflict("SETTLEMENT_HOLD_REQUIRED");
        var existing=ledger.read(id);
        if(existing==null) {
            var checkout=rental.checkout(p.contractId());
            if(!p.checkoutId().equals(checkout.checkoutId())||!"ACTIVE".equals(checkout.contractStatus())) throw conflict("CHECKOUT_CONTEXT_CHANGED");
            var balance=rental.balance(p.contractId());
            if(balance.balanceVersion()!=Math.addExact(e.holdExpectedVersion(),e.holdAmount()>0?1:0)
                    ||balance.heldAmount()!=e.holdAmount()||balance.availableAmount()!=0) throw conflict("DEPOSIT_HOLD_CHANGED");
            if(e.holdAmount()>0) {
                var ack=rental.operation(p.contractId(),id,e.holdOperationId());
                SettlementExecutionService.validateHoldAck(state,ack);
                if(!ack.ackId().equals(e.holdAckId())) throw conflict("HOLD_ACK_MISMATCH");
            }
        }
        var local=ledger.finalizeOffsets(id,owner);
        // Only expose the Payment plan after committed offsets. Idempotent register on every retry.
        var verified=payment.registerPlan(new PaymentSettlementClient.Plan(id,p.checkoutId(),p.contractId(),p.refundDueAmount(),p.additionalDueAmount()));
        requireIdentity(p,verified);
        if(!finalized(p.refundDueAmount(),verified.refundPaidAmount(),verified.refundStatus(),verified.refundEvidenceReferences(),verified.refundEvidenceFinalized()))
            return new Progress(ledger.verification(id),verified);
        if(e.holdAmount()>0&&local.applyAckId()==null) {
            var request=ledger.applyRequest(id,verified);
            var ack=rental.apply(p.contractId(),id,request);
            ledger.recordApply(id,ack);
        }
        if(finalized(p.additionalDueAmount(),verified.additionalPaidAmount(),verified.additionalPaymentStatus(),verified.paymentEvidenceReferences(),verified.additionalPaymentEvidenceFinalized()))
            ledger.applyAdditional(id,verified,owner);
        return new Progress(ledger.verification(id),verified);
    }
    static void requireIdentity(SettlementApprovalService.Plan p,PaymentSettlementClient.Verification v) {
        if(v==null||!p.settlementId().equals(v.settlementId())||!p.checkoutId().equals(v.checkoutId())||!p.contractId().equals(v.contractId())
                ||!Boolean.FALSE.equals(v.cancellationFenced())||v.cancellationFenceId()!=null||!Boolean.FALSE.equals(v.pendingFinancialOperations())
                ||v.verifiedAt()==null||!validReferences(v.refundEvidenceReferences())||!validReferences(v.paymentEvidenceReferences())
                ||!java.util.Collections.disjoint(v.refundEvidenceReferences(),v.paymentEvidenceReferences())) throw conflict("PAYMENT_VERIFICATION_INVALID");
    }
    static boolean validReferences(List<String> refs) {
        return refs!=null&&refs.stream().allMatch(r->r!=null&&!r.isBlank())&&new HashSet<>(refs).size()==refs.size();
    }
    static boolean finalized(long due,Long paid,String status,List<String> references,Boolean finality) {
        return paid!=null&&paid==due&&Boolean.TRUE.equals(finality)&&validReferences(references)
                &&(due==0?"NOT_REQUIRED".equals(status)&&references.isEmpty():"CONFIRMED".equals(status)&&references.size()==1);
    }
    static void requireRefund(SettlementApprovalService.Plan p,PaymentSettlementClient.Verification v) {
        requireIdentity(p,v);
        if(!finalized(p.refundDueAmount(),v.refundPaidAmount(),v.refundStatus(),v.refundEvidenceReferences(),v.refundEvidenceFinalized())) throw conflict("REFUND_EVIDENCE_PENDING");
    }
    static void requireAdditional(SettlementApprovalService.Plan p,PaymentSettlementClient.Verification v) {
        requireRefund(p,v);
        if(!finalized(p.additionalDueAmount(),v.additionalPaidAmount(),v.additionalPaymentStatus(),v.paymentEvidenceReferences(),v.additionalPaymentEvidenceFinalized())) throw conflict("ADDITIONAL_EVIDENCE_PENDING");
    }
    private static ResponseStatusException conflict(String reason){return SettlementDraftService.conflict(reason);}
}
