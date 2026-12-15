package com.rental.billing.service;

import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class SettlementTerminalService {
    private final SettlementTerminalStore terminal;
    private final SettlementExecutionStore executions;
    private final SettlementLedgerService ledger;
    private final RentalSettlementClient rental;
    private final PaymentSettlementClient payment;
    private final boolean enabled;
    public SettlementTerminalService(SettlementTerminalStore terminal,SettlementExecutionStore executions,
            SettlementLedgerService ledger,RentalSettlementClient rental,PaymentSettlementClient payment,
            @Value("${billing.settlement.terminal-enabled:false}") boolean enabled){
        this.terminal=terminal;this.executions=executions;this.ledger=ledger;this.rental=rental;this.payment=payment;this.enabled=enabled;
    }
    public SettlementTerminalStore.Operation complete(UUID id,Authentication actor) {
        requireEnabled(actor);
        var s=executions.read(id);var op=terminal.read(id);var p=s.plan();
        if(op!=null&&!"COMPLETE".equals(op.kind()))throw conflict("SETTLEMENT_CANCELLATION_STARTED");
        if(op!=null&&op.finishedAt()!=null)return op;
        if(op==null) {
            var progress=ledger.advance(id,actor);
            // A real refund is announced even if additional collection/completion is not ready yet.
            if(SettlementLedgerService.finalized(p.refundDueAmount(),progress.payment().refundPaidAmount(),progress.payment().refundStatus(),progress.payment().refundEvidenceReferences(),progress.payment().refundEvidenceFinalized()))
                terminal.recordRefund(id,progress.payment());
            op=terminal.prepareCompletion(id,progress.payment());
        }
        // Same operation on retry, even if Rental already transitioned to ENDED.
        if(op.finishedAt()!=null)return op;
        var ack=rental.complete(p.contractId(),new RentalSettlementClient.CompletionRequest(op.operationId(),p.checkoutId(),id));
        return terminal.finishCompletion(id,ack);
    }
    public SettlementTerminalStore.Operation cancel(UUID id,Authentication actor) {
        requireEnabled(actor);
        var op=terminal.beginCancel(id);var s=executions.read(id);var p=s.plan();
        if(op.finishedAt()!=null)return op;
        if(!op.paymentFenced()) {
            var v=payment.fencePlan(new PaymentSettlementClient.Plan(id,p.checkoutId(),p.contractId(),p.refundDueAmount(),p.additionalDueAmount()),op.fenceId());
            op=terminal.recordFence(id,v);
        }
        if(op.expectedBalanceVersion()==null)return terminal.finishCancel(id,null);
        var ack=rental.release(p.contractId(),id,new RentalSettlementClient.ReleaseRequest(op.operationId(),p.checkoutId(),op.expectedBalanceVersion()));
        return terminal.finishCancel(id,ack);
    }
    static void requireCancellation(SettlementApprovalService.Plan p,SettlementTerminalStore.Operation op,PaymentSettlementClient.Verification v) {
        if(v==null||!p.settlementId().equals(v.settlementId())||!p.contractId().equals(v.contractId())||!p.checkoutId().equals(v.checkoutId())
                ||op.fenceId()==null||!op.fenceId().equals(v.cancellationFenceId())||!Boolean.TRUE.equals(v.cancellationFenced())
                ||!Boolean.FALSE.equals(v.pendingFinancialOperations())||!Boolean.TRUE.equals(v.refundEvidenceFinalized())
                ||!Boolean.TRUE.equals(v.additionalPaymentEvidenceFinalized())||!Long.valueOf(0).equals(v.refundPaidAmount())
                ||!Long.valueOf(0).equals(v.additionalPaidAmount())||!List.of().equals(v.refundEvidenceReferences())||!List.of().equals(v.paymentEvidenceReferences())
                ||!cancelled(p.refundDueAmount(),v.refundStatus())||!cancelled(p.additionalDueAmount(),v.additionalPaymentStatus())||v.verifiedAt()==null)
            throw conflict("PAYMENT_CANCELLATION_FENCE_INVALID");
    }
    static boolean cancelled(long due,String status){return "CANCELLED".equals(status)||(due==0&&"NOT_REQUIRED".equals(status));}
    private void requireEnabled(Authentication actor){BillingAccess.owner(actor);if(!enabled)throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"SETTLEMENT_TERMINAL_DISABLED");}
    private static ResponseStatusException conflict(String code){return SettlementDraftService.conflict(code);}
}