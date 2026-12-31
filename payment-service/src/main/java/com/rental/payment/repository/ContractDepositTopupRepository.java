package com.rental.payment.repository;

import java.util.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import com.rental.payment.entity.DepositPaymentMethod;

@Repository
public class ContractDepositTopupRepository {
    public record Receipt(UUID id, UUID contractId, UUID propertyId, UUID roomId, UUID customerId,
            UUID holdId, UUID collectedBy, long amount, DepositPaymentMethod paymentMethod,
            String evidenceUrl, UUID idempotencyKey, String status, LocalDateTime customerConfirmedAt) {
        public Receipt(UUID id, UUID contractId, UUID propertyId, UUID roomId, UUID customerId,
                UUID holdId, UUID collectedBy, long amount, DepositPaymentMethod paymentMethod,
                String evidenceUrl, UUID idempotencyKey, String status) {
            this(id, contractId, propertyId, roomId, customerId, holdId, collectedBy, amount, paymentMethod,
                    evidenceUrl, idempotencyKey, status, null);
        }
    }
    public record PersonalReceipt(Receipt receipt, LocalDateTime createdAt) {}
    private final JdbcTemplate jdbc;
    public ContractDepositTopupRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void lock(UUID contractId) {
        jdbc.update("INSERT INTO contract_deposit_topup_locks(contract_id) VALUES (?) ON DUPLICATE KEY UPDATE contract_id=contract_id", contractId.toString());
        jdbc.queryForObject("SELECT contract_id FROM contract_deposit_topup_locks WHERE contract_id=? FOR UPDATE", String.class, contractId.toString());
    }
    public List<Receipt> list(UUID contractId) {
        return jdbc.query("SELECT * FROM contract_deposit_topups WHERE contract_id=? ORDER BY created_at,id",
                (row, index) -> receipt(row), contractId.toString());
    }

    public List<PersonalReceipt> byCustomer(UUID customer) {
        return jdbc.query("SELECT * FROM contract_deposit_topups WHERE customer_id=? ORDER BY created_at DESC,id",
                (row, index) -> personalReceipt(row), customer.toString());
    }

    public Optional<PersonalReceipt> lockForCustomer(UUID id, UUID customer) {
        return jdbc.query("SELECT * FROM contract_deposit_topups WHERE id=? AND customer_id=? FOR UPDATE",
                (row, index) -> personalReceipt(row), id.toString(), customer.toString()).stream().findFirst();
    }

    public void confirmCash(UUID id) {
        jdbc.update("UPDATE contract_deposit_topups SET customer_confirmed_at=UTC_TIMESTAMP() WHERE id=?",
                id.toString());
    }

    private PersonalReceipt personalReceipt(ResultSet row) throws SQLException {
        return new PersonalReceipt(receipt(row), row.getObject("created_at", LocalDateTime.class));
    }

    private Receipt receipt(ResultSet r) throws SQLException {
        return new Receipt(UUID.fromString(r.getString("id")), UUID.fromString(r.getString("contract_id")),
                UUID.fromString(r.getString("property_id")), UUID.fromString(r.getString("room_id")),
                UUID.fromString(r.getString("customer_id")), nullableUuid(r.getString("hold_id")),
                UUID.fromString(r.getString("collected_by")), r.getLong("amount"),
                DepositPaymentMethod.valueOf(r.getString("payment_method")), r.getString("evidence_url"),
                UUID.fromString(r.getString("idempotency_key")), r.getString("status"),
                r.getObject("customer_confirmed_at", LocalDateTime.class));
    }
    private UUID nullableUuid(String s) { return s == null ? null : UUID.fromString(s); }
    public void insert(Receipt r) {
        jdbc.update("""
            INSERT INTO contract_deposit_topups(id,contract_id,property_id,room_id,customer_id,hold_id,
                collected_by,amount,payment_method,evidence_url,idempotency_key,status)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            """, r.id().toString(),r.contractId().toString(),r.propertyId().toString(),r.roomId().toString(),
            r.customerId().toString(),r.holdId()==null?null:r.holdId().toString(),r.collectedBy().toString(),
            r.amount(),r.paymentMethod().name(),r.evidenceUrl(),r.idempotencyKey().toString(),r.status());
    }
    public void verify(UUID id, UUID owner) {
        jdbc.update("UPDATE contract_deposit_topups SET status='OWNER_VERIFIED',verified_by=?,verified_at=UTC_TIMESTAMP() WHERE id=? AND status='REPORTED'", owner.toString(),id.toString());
    }
    public void audit(UUID id, UUID owner, String event) {
        jdbc.update("INSERT INTO contract_deposit_topup_audit(id,receipt_id,changed_by,event_type) VALUES (?,?,?,?)",
                UUID.randomUUID().toString(),id.toString(),owner.toString(),event);
    }
}
