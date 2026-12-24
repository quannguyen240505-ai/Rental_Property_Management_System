package com.rental.billing.service;

import com.rental.billing.service.SettlementDraftService.Deduction;
import com.rental.billing.service.SettlementDraftService.Draft;
import com.rental.billing.service.SettlementDraftService.Snapshot;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class SettlementDraftStore {
    private static final String SELECT = """
            SELECT id, contract_id, checkout_id, room_id, property_id, tenant_user_id, checkout_date,
                   status, draft_version, deposit_balance_version, recorded_outstanding_amount,
                   rental_available_amount, pending_deduction_amount
            FROM billing_settlements WHERE checkout_id = ?
            """;
    private static final String READINESS = "PENDING_FINAL_CHARGES_AND_PAYMENT_VERIFICATION";
    private final JdbcTemplate jdbc;

    public SettlementDraftStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional
    public Draft save(Snapshot snapshot, Long expectedDraftVersion) {
        String checkout = snapshot.checkoutId().toString();
        if (expectedDraftVersion == null) {
            // Unique checkout key serializes concurrent draft creation. The duplicate path does not edit the row.
            jdbc.update("""
                    INSERT INTO billing_settlements (id, contract_id, checkout_id, room_id, property_id,
                        tenant_user_id, checkout_date, owner_user_id, status, draft_version,
                        deposit_balance_version, recorded_outstanding_amount, rental_available_amount,
                        pending_deduction_amount)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'DRAFT', 0, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE id = id
                    """, UUID.randomUUID().toString(), snapshot.contractId().toString(), checkout,
                    snapshot.roomId().toString(), snapshot.propertyId().toString(),
                    snapshot.tenantUserId().toString(), Date.valueOf(snapshot.checkoutDate()),
                    snapshot.ownerUserId(), snapshot.balanceVersion(), snapshot.recordedOutstandingAmount(),
                    snapshot.rentalAvailableAmount(), snapshot.pendingDeductionAmount());
        }
        Draft current = find(checkout, true);
        if (!current.contractId().equals(snapshot.contractId()) || !current.roomId().equals(snapshot.roomId())
                || !current.propertyId().equals(snapshot.propertyId())
                || !current.tenantUserId().equals(snapshot.tenantUserId())
                || !current.checkoutDate().equals(snapshot.checkoutDate())) {
            throw SettlementDraftService.conflict("SETTLEMENT_CHECKOUT_IDENTITY_CHANGED");
        }
        if (!"DRAFT".equals(current.status())) {
            throw SettlementDraftService.conflict("SETTLEMENT_DRAFT_NOT_EDITABLE");
        }
        long expected = expectedDraftVersion == null ? 0 : expectedDraftVersion;
        if (current.draftVersion() != expected) {
            throw SettlementDraftService.conflict("SETTLEMENT_DRAFT_VERSION_MISMATCH");
        }
        long next = Math.addExact(expected, 1L);
        String id = current.settlementId().toString();
        int changed = jdbc.update("""
                UPDATE billing_settlements SET owner_user_id = ?, draft_version = ?, deposit_balance_version = ?,
                    recorded_outstanding_amount = ?, rental_available_amount = ?, pending_deduction_amount = ?
                WHERE id = ? AND status = 'DRAFT' AND draft_version = ?
                """, snapshot.ownerUserId(), next, snapshot.balanceVersion(), snapshot.recordedOutstandingAmount(),
                snapshot.rentalAvailableAmount(), snapshot.pendingDeductionAmount(), id, expected);
        if (changed != 1) throw SettlementDraftService.conflict("SETTLEMENT_DRAFT_VERSION_MISMATCH");
        jdbc.update("DELETE FROM billing_settlement_deductions WHERE settlement_id = ?", id);
        int position = 0;
        for (Deduction item : snapshot.deductions()) {
            jdbc.update("""
                    INSERT INTO billing_settlement_deductions
                        (settlement_id, line_number, description, evidence_reference, amount)
                    VALUES (?, ?, ?, ?, ?)
                    """, id, ++position, item.description(), item.evidenceReference(), item.amount());
        }
        return withDeductions(find(checkout, true));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Draft get(UUID checkoutId) {
        return withDeductions(find(checkoutId.toString(), false));
    }

    private Draft find(String checkout, boolean lock) {
        var rows = jdbc.query(SELECT + (lock ? " FOR UPDATE" : ""), this::map, checkout);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "SETTLEMENT_DRAFT_NOT_FOUND");
        return rows.getFirst();
    }

    private Draft map(ResultSet row, int ignored) throws SQLException {
        return new Draft(uuid(row, "id"), uuid(row, "contract_id"), uuid(row, "checkout_id"),
                uuid(row, "room_id"), uuid(row, "property_id"), uuid(row, "tenant_user_id"),
                row.getObject("checkout_date", LocalDate.class), row.getString("status"),
                row.getLong("draft_version"), row.getLong("deposit_balance_version"),
                row.getLong("recorded_outstanding_amount"), row.getLong("rental_available_amount"),
                row.getLong("pending_deduction_amount"), List.of(), READINESS);
    }

    private Draft withDeductions(Draft draft) {
        var items = jdbc.query("""
                SELECT description, evidence_reference, amount FROM billing_settlement_deductions
                WHERE settlement_id = ? ORDER BY line_number
                """, (row, index) -> new Deduction(row.getString("description"),
                row.getString("evidence_reference"), row.getLong("amount")), draft.settlementId().toString());
        return new Draft(draft.settlementId(), draft.contractId(), draft.checkoutId(), draft.roomId(),
                draft.propertyId(), draft.tenantUserId(), draft.checkoutDate(), draft.status(), draft.draftVersion(),
                draft.depositBalanceVersion(), draft.recordedOutstandingAmount(), draft.rentalAvailableAmount(),
                draft.pendingDeductionAmount(), List.copyOf(items), draft.readiness());
    }

    private static UUID uuid(ResultSet row, String column) throws SQLException {
        return UUID.fromString(row.getString(column));
    }
}
