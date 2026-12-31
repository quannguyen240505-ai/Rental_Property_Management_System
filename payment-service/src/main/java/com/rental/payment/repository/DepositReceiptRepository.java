package com.rental.payment.repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.rental.payment.entity.DepositPaymentMethod;
import com.rental.payment.entity.DepositReceipt;
import com.rental.payment.entity.DepositReceiptStatus;

@Repository
public class DepositReceiptRepository {

    private final JdbcTemplate jdbc;

    public DepositReceiptRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void lockHold(UUID holdId) {
        jdbc.update("""
                INSERT INTO deposit_receipt_hold_locks (hold_id) VALUES (?)
                ON DUPLICATE KEY UPDATE hold_id = hold_id
                """, holdId.toString());
        jdbc.queryForObject("""
                SELECT hold_id FROM deposit_receipt_hold_locks
                WHERE hold_id = ? FOR UPDATE
                """, String.class, holdId.toString());
    }

    public Optional<DepositReceipt> findByHoldIdForUpdate(UUID holdId) {
        return jdbc.query("""
                SELECT id, receipt_code, property_id, room_id,
                       hold_id, customer_id, collected_by, amount,
                       payment_method, status, evidence_url, created_at, updated_at, customer_confirmed_at
                FROM deposit_receipts WHERE hold_id = ? FOR UPDATE
                """, (rs, rowNum) -> mapRow(rs), holdId.toString()).stream().findFirst();
    }

    public Optional<DepositReceipt> findByHoldId(UUID holdId) {
        return jdbc.query("SELECT * FROM deposit_receipts WHERE hold_id = ?",
                (rs, rowNum) -> mapRow(rs), holdId.toString()).stream().findFirst();
    }

    public void insert(DepositReceipt receipt) {
        jdbc.update("""
                INSERT INTO deposit_receipts (
                    id, receipt_code, property_id, room_id,
                    hold_id, customer_id, collected_by, amount,
                    payment_method, status, evidence_url,
                    created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                receipt.id().toString(),
                receipt.receiptCode(),
                receipt.propertyId().toString(),
                receipt.roomId().toString(),
                receipt.holdId().toString(),
                receipt.customerId().toString(),
                receipt.collectedBy().toString(),
                receipt.amount(),
                receipt.paymentMethod().name(),
                receipt.status().name(),
                receipt.evidenceUrl(),
                receipt.createdAt(),
                receipt.updatedAt());
    }

    public Optional<DepositReceipt> findById(UUID id) {
        return jdbc.query("""
                SELECT id, receipt_code, property_id, room_id,
                       hold_id, customer_id, collected_by, amount,
                       payment_method, status, evidence_url,
                       created_at, updated_at, customer_confirmed_at
                FROM deposit_receipts
                WHERE id = ?
                """,
                (rs, rowNum) -> mapRow(rs),
                id.toString())
                .stream()
                .findFirst();
    }

    public int verifyOwner(UUID id, UUID owner) {
        return jdbc.update("""
                UPDATE deposit_receipts SET status = 'OWNER_VERIFIED',
                    owner_verified_by = ?, owner_verified_at = UTC_TIMESTAMP(),
                    updated_at = UTC_TIMESTAMP()
                WHERE id = ? AND status IN ('REPORTED', 'CUSTOMER_CONFIRMED')
                """, owner.toString(), id.toString());
    }

    public void recordCollectorRole(UUID id, String role) {
        jdbc.update("UPDATE deposit_receipts SET collected_as = ? WHERE id = ?", role, id.toString());
    }

    public java.util.List<DepositReceipt> byCustomer(UUID customerId) {
        return jdbc.query("""
                SELECT * FROM deposit_receipts WHERE customer_id = ?
                ORDER BY created_at DESC, id DESC
                """, (rs, rowNum) -> mapRow(rs), customerId.toString());
    }

    public boolean customerConfirmed(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT customer_confirmed_at IS NOT NULL FROM deposit_receipts WHERE id = ?
                """, Boolean.class, id.toString()));
    }

    public String cashHandoverStatus(UUID id) {
        return jdbc.query("""
                SELECT CASE
                    WHEN i.receipt_id IS NULL THEN 'NOT_HANDED_OVER'
                    WHEN h.id IS NULL THEN 'UNKNOWN'
                    ELSE h.status
                END
                FROM deposit_receipts r
                LEFT JOIN cash_handover_items i ON i.receipt_id = r.id
                LEFT JOIN cash_handovers h ON h.id = i.handover_id
                    AND h.property_id = r.property_id AND h.staff_id = r.collected_by
                WHERE r.id = ? AND r.collected_as = 'STAFF'
                  AND r.payment_method = 'CASH' AND r.status <> 'CANCELLED'
                """, (rs, n) -> rs.getString(1), id.toString()).stream().findFirst().orElse(null);
    }

    public void confirmCustomer(DepositReceipt receipt, UUID customer) {
        jdbc.update("""
                UPDATE deposit_receipts SET customer_confirmed_at = UTC_TIMESTAMP(),
                    updated_at = UTC_TIMESTAMP(),
                    status = CASE WHEN status = 'REPORTED' THEN 'CUSTOMER_CONFIRMED' ELSE status END
                WHERE id = ?
                """, receipt.id().toString());
        insertAudit(receipt.id(), customer, "CUSTOMER_CONFIRMATION", receipt.status().name(),
                receipt.status() == DepositReceiptStatus.REPORTED ? "CUSTOMER_CONFIRMED" : receipt.status().name());
    }

    public void insertAudit(UUID id, UUID actor, String reason, String oldValue, String newValue) {
        jdbc.update("""
                INSERT INTO deposit_receipt_audit_logs
                    (id, receipt_id, changed_by, change_reason, old_values, new_values, changed_at)
                VALUES (?, ?, ?, ?, JSON_OBJECT('value', ?), JSON_OBJECT('value', ?), UTC_TIMESTAMP())
                """, UUID.randomUUID().toString(), id.toString(), actor.toString(), reason, oldValue, newValue);
    }

    public record AuditEntry(UUID changedBy, String reason, String oldValues, String newValues,
                             java.time.LocalDateTime changedAt) {}

    public java.util.List<AuditEntry> history(UUID id) {
        return jdbc.query("""
                SELECT changed_by, change_reason, old_values, new_values, changed_at
                FROM deposit_receipt_audit_logs WHERE receipt_id = ? ORDER BY changed_at, id
                """, (rs, n) -> new AuditEntry(UUID.fromString(rs.getString(1)), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getTimestamp(5).toLocalDateTime()), id.toString());
    }

    public void insertOwnerVerificationAudit(UUID receiptId, UUID owner, DepositReceiptStatus previousStatus) {
        jdbc.update("""
                INSERT INTO deposit_receipt_audit_logs (
                    id, receipt_id, changed_by, change_reason, old_values, new_values, changed_at
                ) VALUES (?, ?, ?, ?, JSON_OBJECT('status', ?),
                    JSON_OBJECT('status', 'OWNER_VERIFIED', 'owner_verified_by', ?), UTC_TIMESTAMP())
                """, UUID.randomUUID().toString(), receiptId.toString(), owner.toString(),
                "OWNER_VERIFICATION", previousStatus.name(), owner.toString());
    }

    private DepositReceipt mapRow(ResultSet rs) throws SQLException {
        return new DepositReceipt(
                UUID.fromString(rs.getString("id")),
                rs.getString("receipt_code"),
                UUID.fromString(rs.getString("property_id")),
                UUID.fromString(rs.getString("room_id")),
                UUID.fromString(rs.getString("hold_id")),
                UUID.fromString(rs.getString("customer_id")),
                UUID.fromString(rs.getString("collected_by")),
                rs.getLong("amount"),
                DepositPaymentMethod.valueOf(
                        rs.getString("payment_method")),
                DepositReceiptStatus.valueOf(rs.getString("status")),
                rs.getString("evidence_url"),
                rs.getTimestamp("created_at").toLocalDateTime(),
                rs.getTimestamp("updated_at").toLocalDateTime(),
                rs.getObject("customer_confirmed_at", java.time.LocalDateTime.class));
    }
}
