package com.rental.billing.service;

import com.rental.billing.notification.BillingNotification;
import com.rental.billing.notification.NotificationOutbox;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class SettlementTerminalStore {
    public record Operation(UUID operationId,String kind,UUID fenceId,boolean paymentFenced,
            Long expectedBalanceVersion,UUID rentalAckId,Instant finishedAt) {}
    private final JdbcTemplate jdbc;
    private final SettlementExecutionStore executions;
    private final SettlementLedgerStore ledger;
    private final SettlementApprovalStore approvals;
    private final NotificationOutbox outbox;
    public SettlementTerminalStore(JdbcTemplate jdbc,SettlementExecutionStore executions,
            SettlementLedgerStore ledger,SettlementApprovalStore approvals,NotificationOutbox outbox) {
        this.jdbc=jdbc;this.executions=executions;this.ledger=ledger;this.approvals=approvals;this.outbox=outbox;
    }
    static Operation find(JdbcTemplate jdbc,UUID id) {
        return jdbc.query("SELECT * FROM billing_settlement_terminal_operations WHERE settlement_id=?",(r,n)->{
            var at=r.getObject("finished_at",LocalDateTime.class);
            return new Operation(UUID.fromString(r.getString("operation_id")),r.getString("kind"),
                    uuid(r.getString("cancellation_fence_id")),r.getBoolean("payment_fenced"),
                    r.getObject("expected_balance_version",Long.class),uuid(r.getString("rental_ack_id")),
                    at==null?null:at.toInstant(ZoneOffset.UTC));
        },id.toString()).stream().findFirst().orElse(null);
    }
    private static UUID uuid(String s){return s==null?null:UUID.fromString(s);}
    static void requireNotCancelling(JdbcTemplate jdbc,UUID id) {
        var op=find(jdbc,id);
        if(op!=null&&"CANCEL".equals(op.kind())) throw conflict("SETTLEMENT_CANCELLATION_STARTED");
    }
    @Transactional(readOnly=true)
    public Operation read(UUID id){return find(jdbc,id);}
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Operation beginCancel(UUID id) {
        var s=executions.load(id,true);
        var old=find(jdbc,id);
        if(old!=null) {if(!"CANCEL".equals(old.kind())) throw conflict("SETTLEMENT_COMPLETION_STARTED");return old;}
        if(!"APPROVED".equals(s.status())&&!"PROCESSING".equals(s.status())) throw conflict("SETTLEMENT_NOT_CANCELLABLE");
        if(ledger.read(id)!=null) throw conflict("SETTLEMENT_LEDGER_ALREADY_COMMITTED");
        var e=s.execution();
        if(e!=null&&!java.util.List.of("HELD","NO_DEPOSIT").contains(e.stage())) throw conflict("RECOVER_HOLD_BEFORE_CANCEL");
        var rows=approvals.invoices(s.plan().contractId(),true);
        rows.forEach(i->SettlementInvoiceFence.requireNoPending(jdbc,i.invoiceId().toString()));
        Long version=e==null||e.holdAmount()==0?null:Math.addExact(e.holdExpectedVersion(),1L);
        jdbc.update("INSERT INTO billing_settlement_terminal_operations(settlement_id,operation_id,kind,cancellation_fence_id,expected_balance_version) VALUES (?,?,'CANCEL',?,?)",
                id.toString(),UUID.randomUUID().toString(),UUID.randomUUID().toString(),version);
        return find(jdbc,id);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Operation recordFence(UUID id,PaymentSettlementClient.Verification evidence) {
        var s=executions.load(id,true);var op=find(jdbc,id);
        if(op==null||!"CANCEL".equals(op.kind())||ledger.read(id)!=null) throw conflict("CANCELLATION_NOT_READY");
        SettlementTerminalService.requireCancellation(s.plan(),op,evidence);
        if(!op.paymentFenced()) {
            jdbc.update("UPDATE billing_settlement_terminal_operations SET payment_fenced=TRUE WHERE settlement_id=?",id.toString());
            if(jdbc.update("UPDATE billing_settlements SET status='CANCELLED' WHERE id=? AND status IN ('APPROVED','PROCESSING')",id.toString())!=1)
                throw conflict("CANCELLATION_STATE_CHANGED");
        }
        return find(jdbc,id);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Operation finishCancel(UUID id,RentalSettlementClient.Ack ack) {
        var s=executions.load(id,true);var op=find(jdbc,id);
        if(op==null||!"CANCEL".equals(op.kind())||!op.paymentFenced()||!"CANCELLED".equals(s.status())) throw conflict("CANCELLATION_NOT_READY");
        if(op.expectedBalanceVersion()!=null) {
            validateAck(s,op,ack,"RELEASED",s.execution().holdAmount());
        } else if(ack!=null) throw conflict("UNEXPECTED_RELEASE_ACK");
        if(op.finishedAt()!=null){if(!java.util.Objects.equals(op.rentalAckId(),ack==null?null:ack.ackId())) throw conflict("TERMINAL_ACK_MISMATCH");return op;}
        jdbc.update("UPDATE billing_settlement_terminal_operations SET rental_ack_id=?,finished_at=UTC_TIMESTAMP(6) WHERE settlement_id=?",
                ack==null?null:ack.ackId().toString(),id.toString());
        return find(jdbc,id);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Operation prepareCompletion(UUID id,PaymentSettlementClient.Verification evidence) {
        var s=executions.load(id,true);var old=find(jdbc,id);
        if(old!=null){if(!"COMPLETE".equals(old.kind())) throw conflict("SETTLEMENT_CANCELLATION_STARTED");return old;}
        if(!"PROCESSING".equals(s.status())) throw conflict("SETTLEMENT_NOT_PROCESSING");
        SettlementLedgerService.requireAdditional(s.plan(),evidence);
        var l=ledger.read(id);var v=ledger.verification(id);
        if(l==null||!l.additionalApplied()||s.execution()==null||(s.execution().holdAmount()>0&&l.applyAckId()==null)
                ||v.outstandingAmount()!=0||v.pendingFinancialOperations()||!v.ledgerFinalized()) throw conflict("FINANCE_NOT_READY");
        jdbc.update("INSERT INTO billing_settlement_terminal_operations(settlement_id,operation_id,kind) VALUES (?,?,'COMPLETE')",id.toString(),UUID.randomUUID().toString());
        if(jdbc.update("UPDATE billing_settlements SET status='READY_FOR_COMPLETION' WHERE id=? AND status='PROCESSING'",id.toString())!=1) throw conflict("SETTLEMENT_STATE_CHANGED");
        return find(jdbc,id);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Operation finishCompletion(UUID id,RentalSettlementClient.Ack ack) {
        var s=executions.load(id,true);var op=find(jdbc,id);
        if(op==null||!"COMPLETE".equals(op.kind())) throw conflict("FINANCE_NOT_READY");
        validateAck(s,op,ack,"COMPLETED",null);
        if(op.finishedAt()!=null){if(!ack.ackId().equals(op.rentalAckId())) throw conflict("TERMINAL_ACK_MISMATCH");return op;}
        if(!"READY_FOR_COMPLETION".equals(s.status())) throw conflict("FINANCE_NOT_READY");
        jdbc.update("UPDATE billing_settlement_terminal_operations SET rental_ack_id=?,finished_at=UTC_TIMESTAMP(6) WHERE settlement_id=?",ack.ackId().toString(),id.toString());
        if(jdbc.update("UPDATE billing_settlements SET status='COMPLETED' WHERE id=? AND status='READY_FOR_COMPLETION'",id.toString())!=1) throw conflict("SETTLEMENT_STATE_CHANGED");
        notifyTenant(s.plan(),BillingNotification.EventType.SETTLEMENT_COMPLETED,"Quyết toán hoàn tất","Nghĩa vụ tài chính của hợp đồng đã được xử lý xong.");
        return find(jdbc,id);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void recordRefund(UUID id,PaymentSettlementClient.Verification evidence) {
        var s=executions.load(id,true);var p=s.plan();
        requireNotCancelling(jdbc,id);
        SettlementLedgerService.requireRefund(p,evidence);
        if(p.refundDueAmount()==0)return;
        if(ledger.read(id)==null||!java.util.List.of("PROCESSING","READY_FOR_COMPLETION","COMPLETED").contains(s.status())) throw conflict("REFUND_NOT_READY");
        String proof=evidence.refundEvidenceReferences().getFirst();
        var prior=jdbc.queryForList("SELECT evidence_reference FROM billing_settlement_refund_notifications WHERE settlement_id=?",String.class,id.toString());
        if(!prior.isEmpty()){if(!proof.equals(prior.getFirst()))throw conflict("REFUND_EVIDENCE_MISMATCH");return;}
        jdbc.update("INSERT INTO billing_settlement_refund_notifications(settlement_id,evidence_reference) VALUES (?,?)",id.toString(),proof);
        notifyTenant(p,BillingNotification.EventType.DEPOSIT_REFUNDED,"Đã hoàn tiền cọc","Khoản hoàn cọc của bạn đã được xác nhận.");
    }
    private void notifyTenant(SettlementApprovalService.Plan p,BillingNotification.EventType type,String title,String message) {
        var recipient=p.invoices().getFirst().tenantUserId();
        UUID event=UUID.nameUUIDFromBytes(("billing:v1:"+type+":"+p.settlementId()+":"+recipient).getBytes(StandardCharsets.UTF_8));
        outbox.enqueue(new BillingNotification(1,event,type,Instant.now(),recipient,p.settlementId(),new BillingNotification.Payload(title,message)));
    }
    static void validateAck(SettlementExecutionStore.State s,Operation op,RentalSettlementClient.Ack ack,String status,Long amount) {
        if(ack==null||ack.ackId()==null||!op.operationId().equals(ack.operationId())||!status.equals(ack.status())
                ||!s.plan().settlementId().equals(ack.settlementId())||!s.plan().contractId().equals(ack.contractId())
                ||!java.util.Objects.equals(amount,ack.amount()))throw conflict("INVALID_TERMINAL_ACK");
        try{Instant.parse(ack.committedAt());}catch(RuntimeException ex){throw conflict("INVALID_TERMINAL_ACK");}
    }
    private static org.springframework.web.server.ResponseStatusException conflict(String code){return SettlementDraftService.conflict(code);}
}