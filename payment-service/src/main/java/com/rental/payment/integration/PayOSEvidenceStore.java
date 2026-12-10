package com.rental.payment.integration;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;
import com.rental.payment.integration.PayOSPaymentProvider.Inquiry;
import com.rental.payment.integration.PayOSPaymentProvider.SignedTransfer;

@Repository
class PayOSEvidenceStore {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String EVENT_TYPE = "PaymentSucceeded";

    private final JdbcTemplate jdbc;

    PayOSEvidenceStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Transfer(String id, UUID transactionId, long orderCode, String linkId, long amount,
                    String currency, String reference, String fingerprint) {
        boolean sameFinancialFields(Transfer other) {
            return Objects.equals(transactionId, other.transactionId) && orderCode == other.orderCode
                    && linkId.equals(other.linkId) && amount == other.amount && currency.equals(other.currency)
                    && reference.equals(other.reference);
        }
    }

    record Payment(UUID id, String invoiceId, String propertyId, String reservationId, String status, long amount,
                   String currency, boolean eligible) {}

    private record SuccessEvent(String eventId, String eventType, int schemaVersion, String paymentTransactionId,
                                String invoiceId, String propertyId, String reservationId, long amount,
                                String currency, String provider, long orderCode, String paymentLinkId,
                                String providerReference, String verifiedAt) {}

    Transfer insertTransfer(SignedTransfer transfer, UUID transactionId) {
        String key = (transactionId == null ? "PROBE:" : "TRANSFER:") + transfer.reference();
        jdbc.update("""
                INSERT INTO payment_webhook_inbox (id, provider, payment_transaction_id, order_code,
                    payment_link_id, provider_reference, dedupe_key, amount, currency, fingerprint, status, processed_at)
                VALUES (?, 'PAYOS', ?, ?, ?, ?, ?, ?, ?, ?, ?, IF(? IS NULL, CURRENT_TIMESTAMP(6), NULL))
                ON DUPLICATE KEY UPDATE id = payment_webhook_inbox.id
                """, UUID.randomUUID().toString(), transactionId == null ? null : transactionId.toString(),
                transfer.orderCode(), transfer.linkId(), transfer.reference(), key, transfer.amount(), transfer.currency(),
                transfer.fingerprint(), transactionId == null ? "DONE" : "READY",
                transactionId == null ? null : transactionId.toString());
        return jdbc.queryForObject("""
                SELECT * FROM payment_webhook_inbox WHERE provider = 'PAYOS' AND dedupe_key = ? FOR UPDATE
                """, this::mapTransfer, key);
    }

    Optional<Transfer> transfer(String id) {
        return jdbc.query("SELECT * FROM payment_webhook_inbox WHERE id = ?", this::mapTransfer, id).stream().findFirst();
    }

    private Transfer mapTransfer(java.sql.ResultSet row, int index) throws java.sql.SQLException {
        String tx = row.getString("payment_transaction_id");
        return new Transfer(row.getString("id"), tx == null ? null : UUID.fromString(tx),
                row.getLong("order_code"), row.getString("payment_link_id"), row.getLong("amount"),
                row.getString("currency"), row.getString("provider_reference"), row.getString("fingerprint"));
    }

    List<Transfer> transfers(UUID transaction) {
        return jdbc.query("SELECT * FROM payment_webhook_inbox WHERE payment_transaction_id = ?",
                this::mapTransfer, transaction.toString());
    }

    void quarantine(String inboxId, String reason) {
        jdbc.update("""
                UPDATE payment_webhook_inbox SET status = 'MANUAL', last_error = ?, lease_token = NULL,
                    lease_until = NULL, processed_at = COALESCE(processed_at, CURRENT_TIMESTAMP(6))
                WHERE id = ?
                """, reason, inboxId);
    }

    Optional<Payment> lockPayment(UUID id) {
        return jdbc.query("""
                SELECT p.id, p.invoice_id, p.property_id, p.billing_reservation_id, p.status, p.amount, p.currency,
                    p.foundation_managed AND p.reservation_managed AND p.provider_create_claimed
                    AND p.billing_reservation_id IS NOT NULL AND p.billing_applied_at IS NULL
                    AND COALESCE(m.create_attempted, FALSE) AS eligible
                FROM payment_transactions p LEFT JOIN payos_checkout_mapping m ON m.transaction_id = p.id
                WHERE p.id = ? AND p.provider_name = 'PAYOS' FOR UPDATE OF p
                """, (row, index) -> new Payment(id, row.getString("invoice_id"), row.getString("property_id"),
                row.getString("billing_reservation_id"), row.getString("status"), row.getLong("amount"),
                row.getString("currency"), row.getBoolean("eligible")), id.toString()).stream().findFirst();
    }

    boolean hasIntegrityCase(UUID transaction) {
        return !jdbc.queryForList("""
                SELECT id FROM payment_reconciliation_cases WHERE payment_transaction_id = ?
                    AND reason IN ('REFERENCE_CONFLICT','CALLBACK_IDENTITY_MISMATCH','REFERENCE_MISMATCH')
                LIMIT 1
                """, String.class, transaction.toString()).isEmpty();
    }

    void record(UUID transaction, String reason, String key, Long code, String link, String reference,
                Long amount, String currency, String status) {
        jdbc.update("""
                INSERT INTO payment_reconciliation_cases (id, payment_transaction_id, reason, observation_key,
                    order_code, payment_link_id, provider_reference, amount_received, currency, provider_status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE id = payment_reconciliation_cases.id
                """, UUID.randomUUID().toString(), transaction.toString(), reason, key,
                code, link, reference, amount, currency, status);
    }

    void record(Transfer transfer, String reason) {
        record(transfer.transactionId(), reason, transfer.fingerprint(), transfer.orderCode(), transfer.linkId(),
                transfer.reference(), transfer.amount(), transfer.currency(), null);
    }

    void record(Inquiry evidence, String reason, String key) {
        record(evidence.transactionId(), reason, key, evidence.orderCode(), evidence.linkId(), null,
                evidence.receivedAmount(), evidence.currency(), evidence.providerStatus());
    }

    void promote(Payment payment, Inquiry evidence, String reference, boolean callbackVerified) {
        String eventId = UUID.randomUUID().toString();
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        int updated = jdbc.update("""
                UPDATE payment_transactions SET status = 'SUCCESS', verified_at = ?, completed_at = ?,
                    callback_verified = callback_verified OR ?
                WHERE id = ? AND status IN ('PENDING','TIMEOUT') AND billing_applied_at IS NULL
                """, java.sql.Timestamp.from(now), java.sql.Timestamp.from(now), callbackVerified, payment.id().toString());
        if (updated == 0) return;
        var event = new SuccessEvent(eventId, EVENT_TYPE, 1, payment.id().toString(), payment.invoiceId(),
                payment.propertyId(), payment.reservationId(), payment.amount(), payment.currency(),
                "PAYOS", evidence.orderCode(), evidence.linkId(), reference, now.toString());
        jdbc.update("""
                INSERT INTO payment_verification_outbox (id, payment_transaction_id, event_type, schema_version, payload)
                VALUES (?, ?, ?, ?, ?)
                """, eventId, payment.id().toString(), EVENT_TYPE, 1, JSON.writeValueAsString(event));
    }

    boolean hasOutbox(UUID transaction) {
        return !jdbc.queryForList("""
                SELECT id FROM payment_verification_outbox
                WHERE payment_transaction_id = ? AND event_type = 'PaymentSucceeded'
                """, String.class, transaction.toString()).isEmpty();
    }

    void enqueue(int limit) {
        recordUnmappedPayments(limit);
        jdbc.update("""
                INSERT INTO payment_inquiry_jobs (id)
                SELECT p.id FROM payment_transactions p
                JOIN payos_checkout_mapping m ON m.transaction_id = p.id
                LEFT JOIN payment_inquiry_jobs j ON j.id = p.id
                LEFT JOIN payment_verification_outbox o ON o.payment_transaction_id = p.id
                    AND o.event_type = 'PaymentSucceeded'
                WHERE p.provider_name = 'PAYOS' AND p.billing_applied_at IS NULL AND j.id IS NULL
                    AND (m.create_attempted OR NOT p.reservation_managed)
                    AND (p.status IN ('PENDING','TIMEOUT') OR (p.status = 'SUCCESS' AND o.id IS NULL))
                ORDER BY p.initiated_at, p.id LIMIT ?
                ON DUPLICATE KEY UPDATE id = payment_inquiry_jobs.id
                """, limit);
    }

    private void recordUnmappedPayments(int limit) {
        jdbc.update("""
                INSERT INTO payment_reconciliation_cases
                    (id, payment_transaction_id, reason, observation_key, currency, provider_status)
                SELECT UUID(), candidate.id, candidate.reason, 'unmapped', candidate.currency, candidate.status
                FROM (
                    SELECT p.id, p.currency, p.status, p.initiated_at,
                        CASE
                            WHEN p.provider_name <> 'PAYOS' THEN 'UNSUPPORTED_LEGACY_PROVIDER'
                            WHEN NOT p.reservation_managed THEN 'LEGACY_WITHOUT_PAYOS_MAPPING'
                            ELSE 'PROVIDER_CLAIM_WITHOUT_MAPPING'
                        END AS reason
                    FROM payment_transactions p LEFT JOIN payos_checkout_mapping m ON m.transaction_id = p.id
                    WHERE p.billing_applied_at IS NULL AND p.status IN ('PENDING','TIMEOUT','SUCCESS')
                        AND m.transaction_id IS NULL AND (NOT p.reservation_managed OR
                            (p.provider_name = 'PAYOS' AND p.provider_create_claimed
                            AND p.initiated_at < TIMESTAMPADD(MINUTE,-5,CURRENT_TIMESTAMP(6))))
                ) candidate LEFT JOIN payment_reconciliation_cases c ON c.payment_transaction_id = candidate.id
                    AND c.reason = candidate.reason AND c.observation_key = 'unmapped'
                WHERE c.id IS NULL ORDER BY candidate.initiated_at, candidate.id LIMIT ?
                ON DUPLICATE KEY UPDATE id = payment_reconciliation_cases.id
                """, limit);
    }


    String payload(String eventId) {
        return jdbc.queryForObject("SELECT payload FROM payment_verification_outbox WHERE id = ?", String.class, eventId);
    }

    boolean markBillingApplied(UUID transactionId, UUID reservationId, long amount, String currency,
                               java.time.LocalDateTime appliedAt) {
        return jdbc.update("""
                UPDATE payment_transactions SET billing_applied_at = ?
                WHERE id = ? AND billing_reservation_id = ? AND amount = ? AND currency = ?
                    AND status = 'SUCCESS' AND billing_applied_at IS NULL
                """, java.sql.Timestamp.valueOf(appliedAt), transactionId.toString(), reservationId.toString(),
                amount, currency) == 1;
    }

    int closeAfterVerifiedRelease(UUID transactionId, UUID reservationId) {
        return jdbc.update("""
                UPDATE payment_transactions SET status = 'CANCELLED'
                WHERE id = ? AND reservation_managed AND status IN ('PENDING','TIMEOUT')
                    AND provider_create_claimed AND billing_reservation_id = ? AND billing_applied_at IS NULL
                """, transactionId.toString(), reservationId.toString());
    }
}
