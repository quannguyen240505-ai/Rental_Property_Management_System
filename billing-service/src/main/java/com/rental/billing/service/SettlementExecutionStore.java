package com.rental.billing.service;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class SettlementExecutionStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public record Execution(UUID settlementId, String stage, UUID holdOperationId,
            long holdExpectedVersion, long holdAmount, UUID holdAckId) {}
    public record State(SettlementApprovalService.Plan plan, String status, Execution execution) {}
    private final JdbcTemplate jdbc;
    private final SettlementApprovalStore approvals;

    public SettlementExecutionStore(JdbcTemplate jdbc, SettlementApprovalStore approvals) {
        this.jdbc = jdbc;
        this.approvals = approvals;
    }

    @Transactional(readOnly = true)
    public State read(UUID settlementId) { return load(settlementId, false); }

    State load(UUID id, boolean lock) {
        if (id == null) throw SettlementDraftService.badRequest("SETTLEMENT_ID_REQUIRED");
        var rows = jdbc.query("""
                SELECT s.status, p.plan_body FROM billing_settlements s
                JOIN billing_settlement_approved_plans p ON p.settlement_id=s.id
                WHERE s.id=?
                """ + (lock ? " FOR UPDATE" : ""), (r,n) -> new State(
                JSON.readValue(r.getString("plan_body"), SettlementApprovalService.Plan.class),
                r.getString("status"), null), id.toString());
        var row = rows.stream().findFirst().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "APPROVED_SETTLEMENT_NOT_FOUND"));
        if (!id.equals(row.plan().settlementId())) throw SettlementDraftService.conflict("SETTLEMENT_PLAN_ID_MISMATCH");
        var execution = jdbc.query("SELECT * FROM billing_settlement_execution WHERE settlement_id=?" + (lock ? " FOR UPDATE" : ""),
                (r,n) -> new Execution(id, r.getString("stage"), UUID.fromString(r.getString("hold_operation_id")),
                        r.getLong("hold_expected_version"), r.getLong("hold_amount"),
                        r.getString("hold_ack_id") == null ? null : UUID.fromString(r.getString("hold_ack_id"))),
                id.toString()).stream().findFirst().orElse(null);
        return new State(row.plan(), row.status(), execution);
    }

    /** Commit the command identity before network I/O. Never hold a local transaction across HTTP. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public State begin(SettlementApprovalService.Plan checked) {
        var state = load(checked.settlementId(), true);
        SettlementTerminalStore.requireNotCancelling(jdbc,checked.settlementId());
        if (!state.plan().equals(checked)) throw SettlementDraftService.conflict("SETTLEMENT_PLAN_CHANGED");
        if (state.execution() != null && "PROCESSING".equals(state.status())) return state;
        if (!"APPROVED".equals(state.status()) || state.execution() != null)
            throw SettlementDraftService.conflict("SETTLEMENT_NOT_APPROVED");
        SettlementInvoiceFence.lockContract(jdbc, checked.contractId().toString());
        SettlementInvoiceFence.requireOpen(jdbc, checked.contractId().toString());
        if (!approvals.invoices(checked.contractId(), true).equals(checked.invoices()))
            throw SettlementDraftService.conflict("SETTLEMENT_INVOICE_BALANCES_CHANGED");
        for (var invoice : checked.invoices()) {
            SettlementInvoiceFence.requireNoPending(jdbc, invoice.invoiceId().toString());
        }
        long amount = checked.eligibleDepositAmount();
        String stage = amount == 0 ? "NO_DEPOSIT" : "HOLD_PENDING";
        jdbc.update("""
                INSERT INTO billing_settlement_execution(settlement_id,stage,hold_operation_id,
                    hold_expected_version,hold_amount) VALUES (?,?,?,?,?)
                """, checked.settlementId().toString(), stage, UUID.randomUUID().toString(),
                checked.depositBalanceVersion(), amount);
        if (jdbc.update("UPDATE billing_settlements SET status='PROCESSING' WHERE id=? AND status='APPROVED'",
                checked.settlementId().toString()) != 1) throw SettlementDraftService.conflict("SETTLEMENT_NOT_APPROVED");
        return load(checked.settlementId(), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public State recordHold(UUID settlementId, RentalSettlementClient.Ack ack) {
        var state = load(settlementId, true);
        var execution = state.execution();
        if (!"PROCESSING".equals(state.status()) || execution == null)
            throw SettlementDraftService.conflict("SETTLEMENT_NOT_PROCESSING");
        SettlementExecutionService.validateHoldAck(state, ack);
        if ("HELD".equals(execution.stage())) {
            if (!ack.ackId().equals(execution.holdAckId())) throw SettlementDraftService.conflict("HOLD_ACK_MISMATCH");
            return state;
        }
        if (!"HOLD_PENDING".equals(execution.stage())) throw SettlementDraftService.conflict("HOLD_NOT_PENDING");
        if (jdbc.update("""
                UPDATE billing_settlement_execution SET stage='HELD',hold_ack_id=?
                WHERE settlement_id=? AND stage='HOLD_PENDING'
                """, ack.ackId().toString(), settlementId.toString()) != 1)
            throw SettlementDraftService.conflict("HOLD_NOT_PENDING");
        return load(settlementId, true);
    }
}