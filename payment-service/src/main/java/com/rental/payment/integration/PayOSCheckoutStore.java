package com.rental.payment.integration;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class PayOSCheckoutStore {
    private final JdbcTemplate jdbc;

    PayOSCheckoutStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    record Order(UUID transactionId, UUID invoiceId, long orderCode, long amount, String currency,
                 String linkId, String url, String qr) {}

    void allocate(UUID id) {
        jdbc.update("""
                INSERT INTO payos_checkout_mapping (transaction_id)
                SELECT id FROM payment_transactions
                WHERE id = ? AND foundation_managed AND provider_name = 'PAYOS'
                    AND status = 'PENDING' AND billing_applied_at IS NULL
                ON DUPLICATE KEY UPDATE transaction_id = payos_checkout_mapping.transaction_id
                """, id.toString());
    }

    Optional<Order> byTransaction(UUID id) {
        return find("m.transaction_id", id.toString());
    }

    Optional<Order> byOrderCode(long code) {
        return find("m.order_code", code);
    }

    private Optional<Order> find(String column, Object value) {
        return jdbc.query("""
                SELECT m.*, p.invoice_id, p.amount, p.currency
                FROM payos_checkout_mapping m JOIN payment_transactions p ON p.id = m.transaction_id
                WHERE %s = ? AND p.foundation_managed AND p.provider_name = 'PAYOS'
                """.formatted(column), (row, index) -> new Order(
                UUID.fromString(row.getString("transaction_id")), UUID.fromString(row.getString("invoice_id")),
                row.getLong("order_code"), row.getLong("amount"), row.getString("currency"),
                row.getString("payment_link_id"), row.getString("checkout_url"), row.getString("qr_payload")),
                value).stream().findFirst();
    }

    boolean claimCreate(long code) {
        return jdbc.update("""
                UPDATE payos_checkout_mapping m JOIN payment_transactions p ON p.id = m.transaction_id
                SET m.create_attempted = TRUE
                WHERE m.order_code = ? AND NOT m.create_attempted
                    AND p.status = 'PENDING' AND p.billing_applied_at IS NULL
                """, code) == 1;
    }

    boolean saveCheckout(long code, String link, String url, String qr) {
        return jdbc.update("""
                UPDATE payos_checkout_mapping SET payment_link_id = ?, checkout_url = ?, qr_payload = ?
                WHERE order_code = ? AND (payment_link_id IS NULL OR payment_link_id = ?) AND checkout_url IS NULL
                """, link, url, qr, code, link) == 1;
    }

    boolean bindLink(long code, String link) {
        return jdbc.update("""
                UPDATE payos_checkout_mapping SET payment_link_id = ?
                WHERE order_code = ? AND (payment_link_id IS NULL OR payment_link_id = ?)
                """, link, code, link) == 1;
    }
}
