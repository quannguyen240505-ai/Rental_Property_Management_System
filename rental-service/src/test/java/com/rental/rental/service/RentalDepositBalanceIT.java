package com.rental.rental.service;
import com.rental.rental.dto.DepositBalanceResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;
import java.nio.ByteBuffer;
import java.sql.Date;
import java.time.LocalDate;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
@SpringBootTest
@ActiveProfiles("integration")
@Transactional
class RentalDepositBalanceIT {
    @Autowired
    private RentalDepositBalanceService service;
    @Autowired
    private JdbcTemplate jdbc;
    private UUID contractId;
    private static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }
    @BeforeEach
    void setUp() {
        assertEquals(
                "rental_test",
                jdbc.queryForObject("SELECT DATABASE()", String.class)
        );
        UUID tenantId = UUID.randomUUID();
        contractId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO tenant_profiles (id, full_name) VALUES (?, ?)",
                bytes(tenantId),
                "Finance Balance IT Tenant"
        );
        jdbc.update("""
                INSERT INTO rental_contracts
                (id, room_id, tenant_profile_id, status,
                 start_date, end_date, rent_amount,
                 deposit_required, version)
                VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?, ?, 0)
                """,
                bytes(contractId),
                bytes(UUID.randomUUID()),
                bytes(tenantId),
                Date.valueOf(LocalDate.of(2026, 1, 1)),
                Date.valueOf(LocalDate.of(2027, 1, 1)),
                2000000L,
                1000000L
        );
    }
    private UUID receipt(long amount) {
        UUID depositId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO contract_deposits
                (id, contract_id, source_receipt_id, applied_amount)
                VALUES (?, ?, ?, ?)
                """,
                bytes(depositId),
                bytes(contractId),
                bytes(UUID.randomUUID()),
                amount
        );
        return depositId;
    }
    private UUID checkout() {
        UUID checkoutId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO checkout_settlements
                (id, contract_id, checkout_date,
                 used_room_on_checkout_date)
                VALUES (?, ?, ?, FALSE)
                """,
                bytes(checkoutId),
                bytes(contractId),
                Date.valueOf(LocalDate.of(2026, 6, 1))
        );
        return checkoutId;
    }
    @Test
    void noAppliedDepositReturnsZeroBalance() {
        DepositBalanceResponse result =
                service.getBalance(contractId);
        assertEquals(contractId, result.contractId());
        assertEquals("VND", result.currency());
        assertEquals(0L, result.balanceVersion());
        assertEquals(0L, result.totalAppliedAmount());
        assertEquals(0L, result.heldAmount());
        assertEquals(0L, result.availableAmount());
        assertTrue(result.receipts().isEmpty());
    }
    @Test
    void twoReceiptsProduceCorrectAvailableBalance() {
        receipt(400000L);
        receipt(600000L);
        DepositBalanceResponse result =
                service.getBalance(contractId);
        assertEquals(1000000L, result.totalAppliedAmount());
        assertEquals(1000000L, result.availableAmount());
        assertEquals(2, result.receipts().size());
        long remaining = result.receipts().stream()
                .mapToLong(
                        DepositBalanceResponse.ReceiptBalance::remainingAmount
                )
                .sum();
        assertEquals(1000000L, remaining);
    }
    @Test
    void heldAndAppliedReceiptsAreNotDoubleCounted() {
        UUID depositId = receipt(1000000L);
        UUID checkoutId = checkout();
        UUID holdId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO rental_deposit_balances
                (contract_id, balance_version,
                 consumed_amount, refunded_amount)
                VALUES (?, 2, 300000, 200000)
                """,
                bytes(contractId)
        );
        jdbc.update("""
                INSERT INTO rental_deposit_holds
                (id, contract_id, checkout_id,
                 settlement_id, amount, status)
                VALUES (?, ?, ?, ?, 500000, 'APPLIED')
                """,
                bytes(holdId),
                bytes(contractId),
                bytes(checkoutId),
                bytes(UUID.randomUUID())
        );
        jdbc.update("""
                INSERT INTO rental_deposit_hold_receipts
                (id, hold_id, deposit_id, amount)
                VALUES (?, ?, ?, 500000)
                """,
                bytes(UUID.randomUUID()),
                bytes(holdId),
                bytes(depositId)
        );
        DepositBalanceResponse result =
                service.getBalance(contractId);
        assertEquals(2L, result.balanceVersion());
        assertEquals(1000000L, result.totalAppliedAmount());
        assertEquals(0L, result.heldAmount());
        assertEquals(300000L, result.consumedAmount());
        assertEquals(200000L, result.refundedAmount());
        assertEquals(500000L, result.availableAmount());
        assertEquals(500000L,
                result.receipts().get(0).remainingAmount());
    }
}