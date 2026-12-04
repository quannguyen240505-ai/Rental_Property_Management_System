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
                              String provider, String status, String checkoutUrl, boolean billingApplied) {}

    public Optional<Transaction> findByKey(UUID tenant, String key) {
        return find("idempotency_key", tenant, key);
    }

    public Optional<Transaction> findById(UUID tenant, UUID transaction) {
        return find("id", tenant, transaction.toString());
    }

    private Optional<Transaction> find(String column, UUID tenant, String value) {
        return jdbc.query("""
                SELECT id, invoice_id, amount, currency, provider_name, status, checkout_url, billing_applied_at
                FROM payment_transactions WHERE tenant_user_id = ? AND %s = ? AND foundation_managed
                """.formatted(column),
                (row, index) -> new Transaction(UUID.fromString(row.getString("id")),
                        UUID.fromString(row.getString("invoice_id")), row.getLong("amount"),
                        row.getString("currency"), row.getString("provider_name"),
                        row.getString("status"), row.getString("checkout_url"), row.getTimestamp("billing_applied_at") != null), tenant.toString(), value)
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
                     idempotency_key, status, foundation_managed)
                VALUES (?, ?, ?, ?, ?, 'VND', ?, ?, 'PENDING', TRUE)
                """, id.toString(), invoice.toString(), tenant.toString(), property.toString(), amount, provider, key);
    }

    public void storeCheckout(UUID id, String url, String providerReference) {
        jdbc.update("""
                UPDATE payment_transactions SET checkout_url = ?, provider_transaction_id = ?
                WHERE id = ? AND status = 'PENDING' AND checkout_url IS NULL AND foundation_managed
                """, url, providerReference, id.toString());
    }
}
