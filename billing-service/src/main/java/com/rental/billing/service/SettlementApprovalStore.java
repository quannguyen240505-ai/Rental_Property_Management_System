package com.rental.billing.service;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class SettlementApprovalStore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public record InvoiceBalance(UUID invoiceId, String status, UUID propertyId, UUID roomId, UUID tenantUserId,
            Integer periodNumber, long total, long paid, String contextFingerprint) {}
    private final JdbcTemplate jdbc;
    public SettlementApprovalStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public List<InvoiceBalance> invoices(UUID contractId, boolean lock) {
        return jdbc.query("""
                SELECT i.id, i.status, i.property_id, i.room_id, i.tenant_user_id, i.rental_period_number,
                       i.total_amount, i.paid_amount,
                       JSON_UNQUOTE(JSON_EXTRACT(s.context_body, '$.contextFingerprint')) AS fingerprint
                FROM invoices i LEFT JOIN billing_rental_context_snapshots s ON s.invoice_id = i.id
                WHERE i.contract_id=? AND i.status <> 'CANCELLED' ORDER BY i.id
                """ + (lock ? " FOR UPDATE" : ""), (r,n) -> new InvoiceBalance(UUID.fromString(r.getString("id")),
                r.getString("status"), UUID.fromString(r.getString("property_id")), UUID.fromString(r.getString("room_id")),
                UUID.fromString(r.getString("tenant_user_id")), r.getObject("rental_period_number", Integer.class),
                r.getLong("total_amount"), r.getLong("paid_amount"), r.getString("fingerprint")), contractId.toString());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public SettlementApprovalService.Preview approve(SettlementApprovalService.Preview preview, String owner) {
        var plan = preview.plan();
        String id = plan.settlementId().toString();
        var rows = jdbc.queryForList("SELECT status,draft_version FROM billing_settlements WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "SETTLEMENT_NOT_FOUND");
        var row = rows.getFirst();
        if (!"DRAFT".equals(row.get("status")) || ((Number)row.get("draft_version")).longValue() != plan.draftVersion()) {
            throw SettlementDraftService.conflict("SETTLEMENT_DRAFT_VERSION_MISMATCH");
        }
        // A preview cannot authorize movement. Even after approval, execution must re-read
        // Rental and Payment and revalidate invoice balances under the invoice locks.
        if (!invoices(plan.contractId(), true).equals(plan.invoices())) {
            throw SettlementDraftService.conflict("SETTLEMENT_INVOICE_BALANCES_CHANGED");
        }
        jdbc.update("""
                INSERT INTO billing_settlement_approved_plans(settlement_id,final_invoice_id,
                    approved_draft_version,plan_fingerprint,plan_body,approved_by) VALUES (?,?,?,?,?,?)
                """, id, plan.finalInvoiceId().toString(), plan.draftVersion(), preview.planFingerprint(),
                JSON.writeValueAsString(plan), owner);
        if (jdbc.update("UPDATE billing_settlements SET status='APPROVED', draft_version=draft_version+1 WHERE id=? AND status='DRAFT' AND draft_version=?",
                id, plan.draftVersion()) != 1) throw SettlementDraftService.conflict("SETTLEMENT_DRAFT_VERSION_MISMATCH");
        return preview;
    }
}