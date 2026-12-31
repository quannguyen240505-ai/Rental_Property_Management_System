package com.rental.payment.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class CashHandoverRepository {
    public record Item(UUID receiptId, UUID propertyId, UUID holdId, UUID staffId, long amount, String receiptCode) {}

    public record Handover(UUID id, UUID propertyId, UUID staffId, UUID ownerId, long totalAmount,
                           String status, LocalDateTime handedOverAt, LocalDateTime reconciledAt) {}

    private static final String AVAILABLE = """
            SELECT r.id, r.property_id, r.hold_id, r.collected_by, r.amount, r.receipt_code
            FROM deposit_receipts r
            WHERE r.collected_as = 'STAFF' AND r.payment_method = 'CASH' AND r.status <> 'CANCELLED'
            AND NOT EXISTS (SELECT 1 FROM cash_handover_items i WHERE i.receipt_id = r.id)
            """;

    private final JdbcTemplate jdbc;

    public CashHandoverRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Item> available(UUID staffId) {
        return items(AVAILABLE + (staffId == null ? "" : " AND r.collected_by = ?")
                + " ORDER BY r.created_at DESC, r.id", staffId == null ? new Object[0] : new Object[]{staffId.toString()});
    }

    public Optional<Item> lockAvailable(UUID receiptId, UUID staffId) {
        return items(AVAILABLE + " AND r.id = ? AND r.collected_by = ? FOR UPDATE",
                receiptId.toString(), staffId.toString()).stream().findFirst();
    }

    public List<Item> byHandover(UUID id) {
        return items("""
                SELECT r.id, r.property_id, r.hold_id, r.collected_by, i.amount, r.receipt_code
                FROM cash_handover_items i JOIN deposit_receipts r ON r.id = i.receipt_id
                WHERE i.handover_id = ? ORDER BY r.id
                """, id.toString());
    }

    private List<Item> items(String sql, Object... args) {
        return jdbc.query(sql, (rs, n) -> new Item(
                UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)),
                UUID.fromString(rs.getString(3)), UUID.fromString(rs.getString(4)), rs.getLong(5), rs.getString(6)), args);
    }

    public Optional<Handover> find(UUID id, boolean lock) {
        return handovers("WHERE id = ?" + (lock ? " FOR UPDATE" : ""), id.toString()).stream().findFirst();
    }

    public List<Handover> list(UUID staffId) {
        String order = " ORDER BY created_at DESC, id";
        return staffId == null ? handovers(order) : handovers("WHERE staff_id = ?" + order, staffId.toString());
    }

    private List<Handover> handovers(String suffix, Object... args) {
        return jdbc.query("SELECT * FROM cash_handovers " + suffix, (rs, n) -> {
            String owner = rs.getString("owner_id");
            var reconciled = rs.getTimestamp("reconciled_at");
            return new Handover(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("property_id")),
                    UUID.fromString(rs.getString("staff_id")), owner == null ? null : UUID.fromString(owner),
                    rs.getLong("total_amount"), rs.getString("status"),
                    rs.getTimestamp("handed_over_at").toLocalDateTime(),
                    reconciled == null ? null : reconciled.toLocalDateTime());
        }, args);
    }

    public void insert(UUID id, UUID propertyId, UUID staffId, long total, List<Item> items) {
        jdbc.update("""
                INSERT INTO cash_handovers(id, property_id, staff_id, total_amount, handed_over_at)
                VALUES (?, ?, ?, ?, UTC_TIMESTAMP())
                """, id.toString(), propertyId.toString(), staffId.toString(), total);
        for (var item : items) {
            jdbc.update("INSERT INTO cash_handover_items(id, handover_id, receipt_id, amount) VALUES (?, ?, ?, ?)",
                    UUID.randomUUID().toString(), id.toString(), item.receiptId().toString(), item.amount());
        }
    }

    public void receive(UUID id, UUID owner) {
        jdbc.update("""
                UPDATE cash_handovers SET status = 'RECEIVED', owner_id = ?, reconciled_at = UTC_TIMESTAMP()
                WHERE id = ? AND status = 'PENDING'
                """, owner.toString(), id.toString());
    }
}
