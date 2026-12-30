package com.rental.billing.service;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import com.rental.billing.repository.InvoiceRepository;

@Repository
public class SettlementLedgerStore {
    public record Ledger(UUID applyOperationId,long applyExpectedVersion,UUID applyAckId,
            long debtOffsetAmount,long deductionOffsetAmount,boolean additionalApplied,String additionalEvidenceId) {}
    public record Verification(UUID settlementId,UUID checkoutId,UUID contractId,String settlementStatus,
            long debtOffsetAmount,long deductionOffsetAmount,long refundDueAmount,long additionalDueAmount,
            long outstandingAmount,List<String> billingLedgerReferences,UUID depositApplyAckId,
            boolean releaseAllowed,java.time.Instant financeCompletedAt,boolean cancellationFenced,UUID cancellationFenceId,
            boolean pendingFinancialOperations,boolean ledgerFinalized) {}
    private final JdbcTemplate jdbc;
    private final SettlementExecutionStore executions;
    private final SettlementApprovalStore approvals;
    private final InvoiceRepository invoices;
    public SettlementLedgerStore(JdbcTemplate jdbc,SettlementExecutionStore executions,
            SettlementApprovalStore approvals,InvoiceRepository invoices) {
        this.jdbc=jdbc; this.executions=executions; this.approvals=approvals; this.invoices=invoices;
    }
    private SettlementExecutionStore.State locked(UUID id) { return executions.load(id,true); }
    private Ledger ledger(UUID id) {
        return jdbc.query("SELECT * FROM billing_settlement_ledger WHERE settlement_id=?",(r,n)->new Ledger(
            UUID.fromString(r.getString("apply_operation_id")),r.getLong("apply_expected_version"),
            r.getString("apply_ack_id")==null?null:UUID.fromString(r.getString("apply_ack_id")),
            r.getLong("debt_offset_amount"),r.getLong("deduction_offset_amount"),r.getBoolean("additional_applied"),
            r.getString("additional_evidence_id")),id.toString()).stream().findFirst().orElse(null);
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Ledger read(UUID id) { return ledger(id); }
    private List<String> offsetReferences(UUID id) {
        return jdbc.queryForList("SELECT id FROM billing_settlement_ledger_entries WHERE settlement_id=? AND kind IN ('DEBT_OFFSET','DEDUCTION_OFFSET') ORDER BY id",String.class,id.toString());
    }
    private static boolean processing(SettlementExecutionStore.State s) {
        return "PROCESSING".equals(s.status()) && s.execution()!=null && List.of("HELD","NO_DEPOSIT").contains(s.execution().stage());
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Ledger finalizeOffsets(UUID id,String owner) {
        var s=locked(id); var p=s.plan();
        SettlementTerminalStore.requireNotCancelling(jdbc,id);
        if (!processing(s)) throw conflict("SETTLEMENT_HOLD_REQUIRED");
        var existing=ledger(id); if(existing!=null) return existing;
        var rows=approvals.invoices(p.contractId(),true);
        if (!rows.equals(p.invoices())) throw conflict("SETTLEMENT_INVOICE_BALANCES_CHANGED");
        rows.forEach(i->SettlementInvoiceFence.requireNoPending(jdbc,i.invoiceId().toString()));
        long version=Math.addExact(s.execution().holdExpectedVersion(),s.execution().holdAmount()>0?1:0);
        jdbc.update("INSERT INTO billing_settlement_ledger(settlement_id,apply_operation_id,apply_expected_version,debt_offset_amount,deduction_offset_amount) VALUES (?,?,?,?,?)",
            id.toString(),UUID.randomUUID().toString(),version,p.debtOffsetAmount(),p.deductionOffsetAmount());
        applyDebt(id,rows,p.debtOffsetAmount(),"DEBT_OFFSET","SETTLEMENT_DEPOSIT",owner);
        addDeduction(id,p.deductionOffsetAmount(),"DEDUCTION_OFFSET");
        return ledger(id);
    }
    private void applyDebt(UUID id,List<SettlementApprovalStore.InvoiceBalance> rows,long amount,String kind,String source,String owner) {
        long left=amount;
        for(var row:rows) {
            long paid=Math.min(left,row.total()-row.paid()); if(paid==0) continue;
            var invoice=invoices.findByIdForUpdate(row.invoiceId().toString()).orElseThrow(()->conflict("INVOICE_NOT_FOUND"));
            if(invoice.getPaidAmount()!=row.paid() || invoice.getTotalAmount()!=row.total()) throw conflict("INVOICE_BALANCE_CHANGED");
            invoice.applyPayment(paid);
            String app=UUID.randomUUID().toString();
            jdbc.update("INSERT INTO payment_applications(id,invoice_id,source_type,amount,idempotency_key,applied_by) VALUES (?,?,?,?,?,?)",
                    app,row.invoiceId().toString(),source,paid,app,owner);
            jdbc.update("INSERT INTO billing_settlement_ledger_entries(id,settlement_id,kind,invoice_id,application_id,amount) VALUES (?,?,?,?,?,?)",
                    app,id.toString(),kind,row.invoiceId().toString(),app,paid);
            invoices.flush();
            if(invoice.getStatus()==com.rental.billing.entity.InvoiceStatus.PAID) PaymentExtensionService.closeForPaidInvoice(jdbc,invoice.getId());
            left-=paid;
        }
        if(left!=0) throw conflict("SETTLEMENT_DEBT_ALLOCATION_MISMATCH");
    }
    private void addDeduction(UUID id,long amount,String kind) {
        if(amount>0) jdbc.update("INSERT INTO billing_settlement_ledger_entries(id,settlement_id,kind,amount) VALUES (?,?,?,?)",
                UUID.randomUUID().toString(),id.toString(),kind,amount);
    }
    // Refund evidence is immutable and validated before this command is created. Keep the same operation ID on retry.
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public RentalSettlementClient.ApplyRequest applyRequest(UUID id,PaymentSettlementClient.Verification payment) {
        var s=executions.read(id); var p=s.plan(); var l=ledger(id);
        if(!processing(s)||l==null||s.execution().holdAmount()==0) throw conflict("DEPOSIT_APPLY_NOT_READY");
        SettlementLedgerService.requireRefund(p,payment);
        if(approvals.invoices(p.contractId(),false).stream().anyMatch(i->SettlementInvoiceFence.pending(jdbc,i.invoiceId().toString()))) throw conflict("INVOICE_RECONCILIATION_REQUIRED");
        return new RentalSettlementClient.ApplyRequest(l.applyOperationId(),p.checkoutId(),l.applyExpectedVersion(),
                l.debtOffsetAmount(),l.deductionOffsetAmount(),payment.refundPaidAmount(),offsetReferences(id),payment.refundEvidenceReferences());
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Ledger recordApply(UUID id,RentalSettlementClient.Ack ack) {
        var s=locked(id); var l=ledger(id);
        if(!processing(s)||l==null||ack==null||ack.ackId()==null||!"APPLIED".equals(ack.status())
                ||!s.plan().contractId().equals(ack.contractId())||!id.equals(ack.settlementId())
                ||!l.applyOperationId().equals(ack.operationId())||ack.amount()==null||ack.amount()!=s.execution().holdAmount())
            throw conflict("INVALID_DEPOSIT_APPLY_ACK");
        if(l.applyAckId()!=null) {
            if(!l.applyAckId().equals(ack.ackId())) throw conflict("DEPOSIT_APPLY_ACK_MISMATCH");
            return l;
        }
        if(jdbc.update("UPDATE billing_settlement_ledger SET apply_ack_id=? WHERE settlement_id=? AND apply_ack_id IS NULL",ack.ackId().toString(),id.toString())!=1) throw conflict("DEPOSIT_APPLY_ACK_MISMATCH");
        return ledger(id);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Ledger applyAdditional(UUID id,PaymentSettlementClient.Verification payment,String owner) {
        var s=locked(id); var p=s.plan(); var l=ledger(id);
        if(!processing(s)||l==null||(s.execution().holdAmount()>0&&l.applyAckId()==null)) throw conflict("DEPOSIT_APPLY_NOT_READY");
        SettlementLedgerService.requireAdditional(p,payment);
        String proof=p.additionalDueAmount()==0?null:payment.paymentEvidenceReferences().getFirst();
        if(l.additionalApplied()) {
            if(!java.util.Objects.equals(proof,l.additionalEvidenceId())) throw conflict("ADDITIONAL_EVIDENCE_MISMATCH");
            return l;
        }
        var rows=approvals.invoices(p.contractId(),true);
        rows.forEach(i->SettlementInvoiceFence.requireNoPending(jdbc,i.invoiceId().toString()));
        long debt=Math.subtractExact(p.outstandingAmount(),p.debtOffsetAmount());
        long deductions=Math.subtractExact(p.deductionAmount(),p.deductionOffsetAmount());
        if(!matchesOffsets(p,rows)||Math.addExact(debt,deductions)!=p.additionalDueAmount()) throw conflict("SETTLEMENT_INVOICE_BALANCES_CHANGED");
        applyDebt(id,rows,debt,"ADDITIONAL_DEBT","SETTLEMENT_ADDITIONAL",owner);
        addDeduction(id,deductions,"ADDITIONAL_DEDUCTION");
        jdbc.update("UPDATE billing_settlement_ledger SET additional_applied=TRUE,additional_evidence_id=? WHERE settlement_id=?",proof,id.toString());
        return ledger(id);
    }
    static boolean matchesOffsets(SettlementApprovalService.Plan p,List<SettlementApprovalStore.InvoiceBalance> rows) {
        if(rows.size()!=p.invoices().size()) return false;
        long left=p.debtOffsetAmount();
        for(int i=0;i<rows.size();i++) {
            var old=p.invoices().get(i); var now=rows.get(i);
            long used=Math.min(left,old.total()-old.paid());left-=used;
            if(!old.invoiceId().equals(now.invoiceId())||!old.roomId().equals(now.roomId())||!old.propertyId().equals(now.propertyId())
                ||!old.tenantUserId().equals(now.tenantUserId())||old.total()!=now.total()||now.paid()!=old.paid()+used
                ||!java.util.Objects.equals(old.periodNumber(),now.periodNumber())||!java.util.Objects.equals(old.contextFingerprint(),now.contextFingerprint())) return false;
        }
        return left==0;
    }
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public Verification verification(UUID id) {
        var s=executions.read(id); var p=s.plan(); var l=ledger(id);
        long outstanding=0;
        var current=approvals.invoices(p.contractId(),false);
        var terminal=SettlementTerminalStore.find(jdbc,id);
        boolean cancelled=terminal!=null&&"CANCEL".equals(terminal.kind())&&terminal.paymentFenced()&&"CANCELLED".equals(s.status());
        boolean pending=(!cancelled&&l==null)||current.stream().anyMatch(i->SettlementInvoiceFence.pending(jdbc,i.invoiceId().toString()));
        for(var row:current) outstanding=Math.addExact(outstanding,row.total()-row.paid());
        long deductionOutstanding=p.deductionAmount()-(l==null?0:l.deductionOffsetAmount());
        if(l!=null&&l.additionalApplied()) deductionOutstanding=0;
        return new Verification(id,p.checkoutId(),p.contractId(),s.status(),l==null?0:l.debtOffsetAmount(),l==null?0:l.deductionOffsetAmount(),
            p.refundDueAmount(),p.additionalDueAmount(),Math.addExact(outstanding,deductionOutstanding),offsetReferences(id),l==null?null:l.applyAckId(),
            cancelled&&!pending&&l==null,terminal!=null&&"COMPLETE".equals(terminal.kind())?terminal.finishedAt():null,
            cancelled,cancelled?terminal.fenceId():null,pending,l!=null||cancelled);
    }
    private static org.springframework.web.server.ResponseStatusException conflict(String reason) {return SettlementDraftService.conflict(reason);}
}