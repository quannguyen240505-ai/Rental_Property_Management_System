package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.CheckoutRequest;
import com.rental.rental.entity.CheckoutSettlement;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.repository.CheckoutSettlementRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("integration")
class CheckoutHandoverIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired CheckoutSettlementService checkout;
    @Autowired CheckoutSettlementRepository settlements;
    @Autowired TransactionTemplate transaction;
    @Autowired EntityManager entityManager;
    @MockitoBean RentalContractAccessService access;

    private static final LocalDate CHECKOUT_DATE = LocalDate.of(2026, 12, 15);
    private final UUID contract = UUID.randomUUID();
    private final UUID tenant = UUID.randomUUID();
    private boolean fixtureStarted;

    @BeforeEach
    void insertContract() {
        assertEquals("rental_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(3307, jdbc.queryForObject("SELECT @@port", Integer.class));
        fixtureStarted = true;
        jdbc.update("""
                INSERT INTO tenant_profiles (id, user_id, full_name)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 'Handover test tenant')
                """, tenant.toString(), UUID.randomUUID().toString());
        jdbc.update("""
                INSERT INTO rental_contracts
                    (id, room_id, tenant_profile_id, status, start_date, end_date,
                     rent_amount, deposit_required, version)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), 'ACTIVE',
                        '2026-01-01', '2026-12-31', 2000000, 1000000, 0)
                """, contract.toString(), UUID.randomUUID().toString(), tenant.toString());
    }

    @AfterEach
    void deleteFixture() {
        if (fixtureStarted) {
            jdbc.update("DELETE FROM checkout_settlements WHERE contract_id = UUID_TO_BIN(?)", contract.toString());
            jdbc.update("DELETE FROM rental_contracts WHERE id = UUID_TO_BIN(?)", contract.toString());
            jdbc.update("DELETE FROM tenant_profiles WHERE id = UUID_TO_BIN(?)", tenant.toString());
        }
    }

    @Test
    void utcMicrosecondsRoundTripAcrossVietnamMidnight() {
        Instant expected = Instant.parse("2026-12-14T17:00:00.123456Z");
        LocalDateTime utc = LocalDateTime.ofInstant(expected, ZoneOffset.UTC);
        transaction.executeWithoutResult(status -> {
            var settlement = new CheckoutSettlement();
            settlement.setContract(entityManager.getReference(RentalContract.class, contract));
            settlement.setCheckoutDate(CHECKOUT_DATE);
            settlement.confirmHandover(expected);
            settlements.saveAndFlush(settlement);
        });
        assertEquals(expected, handedOverAt());
        assertEquals(utc, jdbc.queryForObject("""
                SELECT handed_over_at FROM checkout_settlements WHERE contract_id = UUID_TO_BIN(?)
                """, (row, index) -> row.getObject(1, LocalDateTime.class), contract.toString()));
    }

    @Test
    void duplicateConfirmationPreservesTimestampAndFinanceFields() {
        checkout.checkout(contract, request());
        Instant confirmed = handedOverAt();
        assertNotNull(confirmed);
        assertThrows(ContractConflictException.class, () -> checkout.checkout(contract, request()));
        assertEquals(confirmed, handedOverAt());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM checkout_settlements WHERE contract_id = UUID_TO_BIN(?)
                    AND applied_deposit IS NULL AND deduction_amount IS NULL AND refund_due IS NULL
                """, Integer.class, contract.toString()));
        assertEquals(CHECKOUT_DATE, checkout.getByContractId(contract).checkoutDate());
    }

    @Test
    void rollbackAfterFlushLeavesNoSettlementOrTimestamp() {
        transaction.executeWithoutResult(status -> {
            checkout.checkout(contract, request());
            assertNotNull(handedOverAt());
            status.setRollbackOnly();
        });
        assertTrue(settlements.findByContract_Id(contract).isEmpty());
        checkout.checkout(contract, request());
        assertNotNull(handedOverAt());
    }

    @Test
    void legacyCheckoutWithoutHandoverTimestampRemainsNull() {
        jdbc.update("""
                INSERT INTO checkout_settlements (id, contract_id, checkout_date)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), ?)
                """, UUID.randomUUID().toString(), contract.toString(), CHECKOUT_DATE);
        assertNull(handedOverAt());
        assertThrows(ContractConflictException.class, () -> checkout.checkout(contract, request()));
        assertNull(handedOverAt());
    }

    private CheckoutRequest request() {
        return new CheckoutRequest(CHECKOUT_DATE, null, true);
    }

    private Instant handedOverAt() {
        return settlements.findByContract_Id(contract).orElseThrow().getHandedOverAt();
    }
}
