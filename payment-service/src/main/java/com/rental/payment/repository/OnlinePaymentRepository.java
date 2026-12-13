package com.rental.payment.repository;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class OnlinePaymentRepository {
    private final JdbcTemplate jdbc;

    public OnlinePaymentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record Transaction(UUID id, UUID invoiceId, long amount, String currency,
                              String provider, String status, String checkoutUrl, String qrPayload, boolean billingApplied) {
        public Transaction withoutQr() {
            return qrPayload == null ? this :
                    new Transaction(id, invoiceId, amount, currency, provider, status, checkoutUrl, null, billingApplied);
        }
    }

    public Optional<Transaction> findByKey(UUID tenant, String key) {
        return find("idempotency_key", tenant, key);
    }

    public Optional<Transaction> findById(UUID tenant, UUID transaction) {
        return find("id", tenant, transaction.toString());
    }

    private Optional<Transaction> find(String column, UUID tenant, String value) {
        return jdbc.query("""
                SELECT p.id, p.invoice_id, p.amount, p.currency, p.provider_name, p.status, p.checkout_url,
                       p.billing_applied_at,
                       CASE WHEN p.status = 'PENDING' AND p.billing_applied_at IS NULL AND p.provider_name = 'PAYOS'
                            AND p.reservation_managed AND p.provider_create_claimed AND p.billing_reservation_id IS NOT NULL
                            AND m.create_attempted AND m.payment_link_id IS NOT NULL AND m.checkout_url IS NOT NULL
                            AND NULLIF(TRIM(m.qr_payload), '') IS NOT NULL AND CHAR_LENGTH(m.qr_payload) <= 4096
                            AND NOT EXISTS (
                                SELECT 1 FROM payment_reconciliation_cases c
                                WHERE c.payment_transaction_id = p.id AND c.status = 'OPEN'
                            )
                       THEN m.qr_payload END AS qr_payload
                FROM payment_transactions p LEFT JOIN payos_checkout_mapping m ON m.transaction_id = p.id
                WHERE p.tenant_user_id = ? AND p.%s = ? AND p.foundation_managed
                """.formatted(column),
                (row, index) -> new Transaction(UUID.fromString(row.getString("id")),
                        UUID.fromString(row.getString("invoice_id")), row.getLong("amount"),
                        row.getString("currency"), row.getString("provider_name"),
                        row.getString("status"), row.getString("checkout_url"), row.getString("qr_payload"),
                        row.getTimestamp("billing_applied_at") != null), tenant.toString(), value)
                .stream().findFirst();
    }

    public boolean hasUnresolved(UUID invoice) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM payment_transactions
                    WHERE invoice_id = ? AND billing_applied_at IS NULL
                    AND status IN ('PENDING', 'TIMEOUT', 'SUCCESS'))
                """, Boolean.class, invoice.toString()));
    }

    public void insert(UUID id, UUID invoice, UUID tenant, UUID property, long amount, String provider, String key) {
        jdbc.update("""
                INSERT INTO payment_transactions
                    (id, invoice_id, tenant_user_id, property_id, amount, currency, provider_name,
                     idempotency_key, status, foundation_managed, reservation_managed)
                VALUES (?, ?, ?, ?, ?, 'VND', ?, ?, 'PENDING', TRUE, TRUE)
                """, id.toString(), invoice.toString(), tenant.toString(), property.toString(), amount, provider, key);
    }

    public record ReservationProgress(boolean managed, UUID reservationId, boolean createClaimed) {}

    public ReservationProgress reservationProgress(UUID id) {
        return jdbc.queryForObject("""
                SELECT reservation_managed, billing_reservation_id, provider_create_claimed
                FROM payment_transactions WHERE id = ? AND foundation_managed
                """, (row, index) -> {
                    String reservation = row.getString("billing_reservation_id");
                    return new ReservationProgress(row.getBoolean("reservation_managed"),
                            reservation == null ? null : UUID.fromString(reservation),
                            row.getBoolean("provider_create_claimed"));
                }, id.toString());
    }

    public void linkReservation(UUID id, UUID reservationId) {
        jdbc.update("""
                UPDATE payment_transactions SET billing_reservation_id = ?
                WHERE id = ? AND reservation_managed AND status = 'PENDING' AND billing_reservation_id IS NULL
                """, reservationId.toString(), id.toString());
    }

    public boolean claimProviderCreate(UUID id, UUID reservationId) {
        return jdbc.update("""
                UPDATE payment_transactions SET provider_create_claimed = TRUE
                WHERE id = ? AND reservation_managed AND status = 'PENDING' AND NOT provider_create_claimed
                    AND billing_reservation_id = ?
                """, id.toString(), reservationId.toString()) == 1;
    }

    public void closeWithoutProvider(UUID id) {
        jdbc.update("""
                UPDATE payment_transactions SET status = 'FAILED'
                WHERE id = ? AND reservation_managed AND status = 'PENDING' AND NOT provider_create_claimed
                """, id.toString());
    }

    public void closeAfterVerifiedRelease(UUID id, UUID reservationId) {
        jdbc.update("""
                UPDATE payment_transactions SET status = 'CANCELLED'
                WHERE id = ? AND reservation_managed AND status = 'PENDING' AND provider_create_claimed
                    AND billing_reservation_id = ?
                """, id.toString(), reservationId.toString());
    }

    public void storeCheckout(UUID id, String url, String providerReference) {
        jdbc.update("""
                UPDATE payment_transactions SET checkout_url = ?, provider_transaction_id = ?
                WHERE id = ? AND status = 'PENDING' AND checkout_url IS NULL AND foundation_managed
                """, url, providerReference, id.toString());
    }
}
