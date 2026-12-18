package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.ContractDeposit;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.repository.ContractDepositRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = "eureka.client.enabled=false")
@ActiveProfiles("integration")
@Import(DepositApplicationService.class)
class DepositBalanceVersionIT {
    enum Flow { RESERVATION, FINANCE_DEPOSIT, FINANCE_TOPUP }

    @Autowired private DepositApplicationService reservationService;
    @Autowired private ApplyContractDepositService financeService;
    @Autowired private ContractDepositRepository deposits;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockitoBean private PaymentVerificationClient paymentVerification;
    @MockitoBean private ReservationVerificationClient reservationVerification;
    @MockitoBean private PaymentReceiptClient payment;
    @MockitoBean private RentalContractAccessService access;

    private UUID tenant, user, room, hold, reservation, first, second;
    private boolean fixtureCreated;

    @BeforeEach
    void setUp() {
        assertEquals("rental_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
        tenant = UUID.randomUUID();
        user = UUID.randomUUID();
        room = UUID.randomUUID();
        hold = UUID.randomUUID();
        reservation = UUID.randomUUID();
        first = UUID.randomUUID();
        second = UUID.randomUUID();
        jdbc.update("INSERT INTO tenant_profiles (id,user_id,full_name) VALUES (?,?,?)",
                bytes(tenant), bytes(user), "Deposit version IT");
        fixtureCreated = true;
        for (UUID contract : List.of(first, second)) {
            jdbc.update("""
                    INSERT INTO rental_contracts
                    (id,room_id,tenant_profile_id,status,start_date,end_date,rent_amount,deposit_required,version)
                    VALUES (?,?,?,'DRAFT','2027-01-01','2027-02-01',2000000,1000000,0)
                    """, bytes(contract), bytes(room), bytes(tenant));
        }
        when(reservationVerification.verifyReservation(reservation)).thenReturn(
                new ReservationVerificationClient.VerifiedReservation(reservation, room, user, true));
    }

    @AfterEach
    void cleanUp() {
        if (!fixtureCreated) return;
        for (UUID contract : List.of(first, second)) {
            jdbc.update("DELETE FROM rental_deposit_balances WHERE contract_id=?", bytes(contract));
            jdbc.update("DELETE FROM contract_deposits WHERE contract_id=?", bytes(contract));
            jdbc.update("DELETE FROM rental_contracts WHERE id=?", bytes(contract));
        }
        jdbc.update("DELETE FROM room_activation_locks WHERE room_id=?", bytes(room));
        jdbc.update("DELETE FROM tenant_profiles WHERE id=?", bytes(tenant));
    }

    private byte[] bytes(UUID id) {
        return RentalFinanceOperationStore.bytes(id);
    }

    private UUID receipt(long amount, boolean eligible) {
        UUID id = UUID.randomUUID();
        when(paymentVerification.verifyReceipt(id)).thenReturn(
                new PaymentVerificationClient.VerifiedPayment(id, reservation, amount, eligible));
        var verified = new PaymentReceiptClient.Receipt(id, hold, room, user, amount,
                eligible ? "OWNER_VERIFIED" : "REPORTED", eligible, eligible);
        when(payment.verify(id)).thenReturn(verified);
        when(payment.verifyTopup(any(UUID.class), org.mockito.ArgumentMatchers.eq(id))).thenReturn(verified);
        return id;
    }

    private void apply(Flow flow, UUID contract, UUID receipt) {
        switch (flow) {
            case RESERVATION -> reservationService.applyVerifiedReceipt(contract, receipt);
            case FINANCE_DEPOSIT -> financeService.apply(contract, receipt);
            case FINANCE_TOPUP -> financeService.applyTopup(contract, receipt);
        }
    }

    private long version(UUID contract) {
        return jdbc.queryForObject("""
                SELECT COALESCE(MAX(balance_version),0) FROM rental_deposit_balances WHERE contract_id=?
                """, Long.class, bytes(contract));
    }

    private void state(String label, UUID contract, long before, long after, long count, long sum) {
        assertEquals(after, version(contract));
        assertEquals(count, jdbc.queryForObject("SELECT COUNT(*) FROM contract_deposits WHERE contract_id=?",
                Long.class, bytes(contract)));
        assertEquals(sum, deposits.sumAppliedAmountByContractId(contract));
        System.out.printf("VERSION %s %d -> %d; receipts=%d; total=%d%n", label, before, after, count, sum);
    }

    private void expectConflict(Flow flow, UUID contract, UUID receipt) {
        if (flow == Flow.RESERVATION) {
            assertThrows(ContractConflictException.class, () -> apply(flow, contract, receipt));
        } else {
            ResponseStatusException failure = assertThrows(ResponseStatusException.class,
                    () -> apply(flow, contract, receipt));
            assertEquals(409, failure.getStatusCode().value());
        }
    }

    @ParameterizedTest
    @EnumSource(Flow.class)
    void newReceiptTopupReplayAndOrderedQuery(Flow flow) {
        UUID initial = receipt(400000, true);
        UUID topup = receipt(200000, true);
        state(flow + " initial baseline", first, 0, 0, 0, 0);
        apply(flow, first, initial);
        state(flow + " new receipt", first, 0, 1, 1, 400000);
        // Give the ordered query unambiguous timestamps, independent of clock resolution.
        jdbc.update("UPDATE contract_deposits SET created_at='2026-01-01 00:00:00' WHERE source_receipt_id=?",
                bytes(initial));
        Flow next = flow == Flow.FINANCE_DEPOSIT ? Flow.FINANCE_TOPUP : flow;
        apply(next, first, topup);
        state(flow + " second receipt/topup", first, 1, 2, 2, 600000);
        jdbc.update("UPDATE contract_deposits SET created_at='2026-01-02 00:00:00' WHERE source_receipt_id=?",
                bytes(topup));
        assertEquals(List.of(initial, topup), deposits.findByContract_IdOrderByCreatedAtAsc(first)
                .stream().map(ContractDeposit::getSourceReceiptId).toList());
        state(flow + " ordered query", first, 2, 2, 2, 600000);

        if (flow == Flow.RESERVATION) {
            expectConflict(flow, first, initial);
            expectConflict(next, first, topup);
        } else {
            apply(flow, first, initial);
            apply(next, first, topup);
        }
        state(flow + " replay", first, 2, 2, 2, 600000);
        expectConflict(flow, second, initial);
        state(flow + " foreign receipt owner", first, 2, 2, 2, 600000);
        state(flow + " foreign receipt target", second, 0, 0, 0, 0);
        expectConflict(flow, first, receipt(500000, true));
        expectConflict(flow, first, receipt(100000, false));
        state(flow + " rejected", first, 2, 2, 2, 600000);
    }

    @ParameterizedTest
    @EnumSource(Flow.class)
    void rollbackRevertsNativeInsertAndUpdate(Flow flow) {
        var transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        UUID initial = receipt(400000, true);
        transaction.executeWithoutResult(status -> {
            apply(flow, first, initial);
            state(flow + " rollback insert inside", first, 0, 1, 1, 400000);
            status.setRollbackOnly();
        });
        state(flow + " rollback insert committed state", first, 0, 0, 0, 0);
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM rental_deposit_balances WHERE contract_id=?",
                Long.class, bytes(first)));
        apply(flow, first, initial);
        state(flow + " retry after rollback", first, 0, 1, 1, 400000);
        UUID extra = receipt(200000, true);
        transaction.executeWithoutResult(status -> {
            apply(flow, first, extra);
            state(flow + " rollback update inside", first, 1, 2, 2, 600000);
            status.setRollbackOnly();
        });
        state(flow + " rollback update committed state", first, 1, 1, 1, 400000);
        assertTrue(deposits.findBySourceReceiptId(extra).isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Flow.class)
    void concurrentSameContractReceipt(Flow flow) throws Exception {
        UUID id = receipt(400000, true);
        List<Boolean> results = race(flow, first, flow, first, id);
        assertEquals(flow == Flow.RESERVATION ? 1 : 2, results.stream().filter(Boolean::booleanValue).count());
        state(flow + " concurrent same contract", first, 0, 1, 1, 400000);
    }

    @ParameterizedTest
    @EnumSource(Flow.class)
    void concurrentDifferentContractsReceipt(Flow flow) throws Exception {
        UUID id = receipt(400000, true);
        if (flow == Flow.RESERVATION) {
            // Both receipt-exists checks complete before either insert; exercise the DB unique constraint.
            var barrier = new CyclicBarrier(2);
            when(paymentVerification.verifyReceipt(id)).thenAnswer(invocation -> {
                barrier.await(10, TimeUnit.SECONDS);
                return new PaymentVerificationClient.VerifiedPayment(id, reservation, 400000L, true);
            });
        }
        List<Boolean> results = race(flow, first, flow, second, id);
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        assertWinner(flow + " concurrent different contracts", id);
    }

    @Test
    void concurrentMixedFlowsShareReceiptUniqueness() throws Exception {
        UUID id = receipt(400000, true);
        List<Boolean> results = race(Flow.RESERVATION, first, Flow.FINANCE_DEPOSIT, second, id);
        assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
        assertWinner("mixed concurrent", id);
    }

    private void assertWinner(String label, UUID id) {
        assertEquals(1L, version(first) + version(second));
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM contract_deposits WHERE source_receipt_id=?",
                Long.class, bytes(id)));
        for (UUID contract : List.of(first, second)) {
            long v = version(contract);
            state(label, contract, 0, v, v, v * 400000);
        }
    }

    private List<Boolean> race(Flow a, UUID ca, Flow b, UUID cb, UUID receipt) throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<Boolean> left = executor.submit(() -> attempt(start, a, ca, receipt));
            Future<Boolean> right = executor.submit(() -> attempt(start, b, cb, receipt));
            start.countDown();
            return List.of(left.get(30, TimeUnit.SECONDS), right.get(30, TimeUnit.SECONDS));
        }
    }

    private boolean attempt(CountDownLatch start, Flow flow, UUID contract, UUID receipt) throws Exception {
        assertTrue(start.await(10, TimeUnit.SECONDS));
        try {
            apply(flow, contract, receipt);
            return true;
        } catch (ContractConflictException ex) {
            return false;
        } catch (ResponseStatusException ex) {
            assertEquals(409, ex.getStatusCode().value());
            return false;
        } catch (DataIntegrityViolationException ex) {
            assertTrue(ex.getMostSpecificCause().getMessage().contains("uq_contract_deposit_source_receipt"));
            return false;
        }
    }
}
