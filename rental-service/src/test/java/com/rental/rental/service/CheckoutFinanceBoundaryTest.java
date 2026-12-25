package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.controller.OccupancyCertificationController;
import com.rental.rental.dto.BillingSettlementVerificationResponse;
import com.rental.rental.dto.CertifyOccupancyRequest;
import com.rental.rental.dto.CheckoutRequest;
import com.rental.rental.dto.DepositBalanceResponse;
import com.rental.rental.dto.FinanceCompletionRequest;
import com.rental.rental.dto.FinanceOperationAckResponse;
import com.rental.rental.dto.PaymentSettlementVerificationResponse;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.entity.CheckoutSettlement;
import com.rental.rental.entity.ContractOccupancyInterval;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.entity.TenantProfile;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;
import com.rental.rental.repository.CheckoutSettlementRepository;
import com.rental.rental.repository.ContractDepositRepository;
import com.rental.rental.repository.ContractOccupancyIntervalRepository;
import com.rental.rental.repository.RentalContractRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CheckoutFinanceBoundaryTest {
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final Instant VERIFIED_AT = Instant.parse("2026-12-25T00:00:00Z");
    private static final LocalDate NOMINAL_END = LocalDate.of(2027, 1, 1);
    private static final LocalDate START = LocalDate.of(2026, 12, 1);
    private static final LocalDate END = LocalDate.of(2026, 12, 20);

    @Mock RentalContractRepository contracts;
    @Mock ContractDepositRepository deposits;
    @Mock CheckoutSettlementRepository checkouts;
    @Mock BillingPeriodSnapshotRepository snapshots;
    @Mock ContractOccupancyIntervalRepository occupancy;
    @Mock BillingContextRoomClient rooms;
    @Mock RentalContractAccessService access;
    @Mock RentalDepositBalanceService balances;
    @Mock RentalFinanceOperationStore operations;
    @Mock ObjectProvider<RentalFinanceCompletionEvidenceClient> evidenceClients;
    @Mock RentalFinanceCompletionEvidenceClient evidenceClient;
    @Mock JdbcTemplate jdbc;

    private final UUID contractId = UUID.randomUUID();
    private final UUID checkoutId = UUID.randomUUID();
    private final UUID settlementId = UUID.randomUUID();
    private final UUID operationId = UUID.randomUUID();
    private final RentalContract contract = new RentalContract();
    private RentalFinanceCompletionService financeService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(contract, "id", contractId);
        contract.setRoomId(UUID.randomUUID());
        contract.setStatus(ContractStatus.ACTIVE);
        contract.setStartDate(START);
        contract.setEndDate(END);
        when(contracts.findByIdForUpdate(contractId)).thenReturn(Optional.of(contract));
        financeService = new RentalFinanceCompletionService(
                contracts, checkouts, balances, operations, evidenceClients, jdbc);
    }

    @ParameterizedTest(name = "checkout={0}, used={1}, expected cutoff={2}, rejection={3}")
    @CsvSource({
            "2026-11-30, false,           , BEFORE_START",
            "2026-11-30, true,            , BEFORE_START",
            "2026-12-01, false,           , CANCELLATION",
            "2026-12-01, true,  2026-12-02,",
            "2026-12-10, false, 2026-12-10,",
            "2026-12-10, true,  2026-12-11,",
            "2026-12-19, false, 2026-12-19,",
            "2026-12-19, true,  2026-12-20,",
            "2026-12-20, false, 2026-12-20,",
            "2026-12-20, true,  2026-12-20,",
            "2026-12-21, false, 2026-12-20,",
            "2026-12-21, true,  2026-12-20,"
    })
    void checksHandoverCertificationAndFinanceAtBoundaries(
            LocalDate date, boolean used, LocalDate cutoff, Rejection rejection) {
        if (rejection != null) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> checkoutOn(date).checkout(contractId, new CheckoutRequest(date, null, used)));
            assertEquals(rejection.message, error.getMessage());
            verifyNoInteractions(checkouts, deposits, snapshots, operations, jdbc);
            verify(contracts, never()).saveAndFlush(any());
            assertEquals(ContractStatus.ACTIVE, contract.getStatus());
            return;
        }

        recordHandover(date, used);
        LocalDate completionDay = date.isAfter(cutoff) ? date : cutoff;
        assertCertificationAndBillingCutoff(completionDay, cutoff);
        assertFinanceCompletes(completionDay);
    }

    @ParameterizedTest(name = "one billable day: checkout {0}, room used = {1}")
    @CsvSource({"2026-12-01, true", "2026-12-02, false"})
    void completesOneDayTermAtItsExclusiveEnd(LocalDate date, boolean used) {
        contract.setEndDate(START.plusDays(1));

        recordHandover(date, used);
        LocalDate end = contract.getEndDate();
        assertCertificationAndBillingCutoff(end, end);
        assertFinanceCompletes(end);
    }

    @Test
    void keepsTodaysHandoverAndCompletesFinanceWhenTheUsedDayHasEnded() {
        LocalDate todayInVietnam = LocalDate.of(2026, 12, 25);
        contract.setEndDate(LocalDate.of(2026, 12, 31));
        recordHandover(todayInVietnam, true);

        assertFinanceNotYetReady(todayInVietnam);
        assertFinanceCompletes(todayInVietnam.plusDays(1));
    }

    @Test
    void refusesToCertifyAPeriodWithoutBillableDaysEvenAfterNominalEnd() {
        contract.setEndDate(NOMINAL_END.plusMonths(1));
        recordHandover(END, false);
        var snapshot = billingPeriod(NOMINAL_END, NOMINAL_END.plusMonths(1));

        var error = assertThrows(ResponseStatusException.class,
                () -> certificationOn(NOMINAL_END.plusMonths(1)).certify(
                        contractId, 1, true, "Verified occupancy"));
        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertEquals("Billing period has no billable days", error.getReason());
        assertFalse(snapshot.getOccupancyCertified());
        verify(snapshots, never()).save(any());
        verifyNoInteractions(occupancy);
    }

    @Test
    void replaysCompletionAfterLateHandoverWithoutWritingAnotherCompletionOrRelease() {
        LocalDate late = END.plusDays(1);
        recordHandover(late, true);
        var ack = assertFinanceCompletes(late);
        when(operations.replay(eq(operationId), eq(contractId), eq(settlementId), eq("FINANCE_COMPLETION"),
                anyString())).thenReturn(Optional.of(ack));

        assertSame(ack, completeOn(late));
        verify(evidenceClient).verifyForCompletion(settlementId);
        verify(contracts).saveAndFlush(contract);
        verify(jdbc).update(contains("INSERT INTO rental_finance_completions"), any(Object[].class));
        verify(jdbc).update(contains("INSERT INTO rental_property_release_intents"), any(Object[].class));
    }

    @Test
    void aStoredFutureCheckoutCannotCertifyOrCompleteAtTheCappedEnd() {
        var checkout = new CheckoutSettlement();
        ReflectionTestUtils.setField(checkout, "id", checkoutId);
        ReflectionTestUtils.setField(checkout, "createdAt",
                LocalDateTime.ofInstant(clockOn(END).instant(), ZoneOffset.UTC));
        checkout.setCheckoutDate(END.plusDays(1));
        checkout.setUsedRoomOnCheckoutDate(true);
        checkout.confirmHandover(clockOn(END).instant());
        when(checkouts.findByContract_Id(contractId)).thenReturn(Optional.of(checkout));
        var snapshot = billingPeriod(START, NOMINAL_END);

        var certificationError = assertThrows(ResponseStatusException.class,
                () -> certificationOn(END).certify(contractId, 1, true, "Verified occupancy"));
        assertEquals("Billing period has not ended yet", certificationError.getReason());
        assertFalse(snapshot.getOccupancyCertified());
        verify(snapshots, never()).save(any());

        var financeError = assertThrows(ContractConflictException.class, () -> completeOn(END));
        assertEquals("Checkout date cannot be in the future", financeError.getMessage());
        verifyNoInteractions(balances, evidenceClients, jdbc);
        verify(contracts, never()).saveAndFlush(any());
    }

    @Test
    void keepsUnpaidAdditionalObligationBlockingCompletionAfterLateHandover() {
        LocalDate late = END.plusDays(1);
        recordHandover(late, true);
        stubFinanceEvidence(100L);

        var error = assertThrows(ContractConflictException.class, () -> completeOn(late));
        assertEquals("Additional payment is not fully collected", error.getMessage());
        assertEquals(ContractStatus.ACTIVE, contract.getStatus());
        verify(evidenceClient).verifyForCompletion(settlementId);
        verify(contracts, never()).saveAndFlush(any());
        verifyNoInteractions(jdbc);
        verify(operations, never()).save(any(), any(), any(), any(), any(), any(), any());
    }

    private Clock clockOn(LocalDate day) {
        return Clock.fixed(day.atStartOfDay(VIETNAM).toInstant(), VIETNAM);
    }

    private CheckoutSettlementService checkoutOn(LocalDate day) {
        return new CheckoutSettlementService(contracts, deposits, checkouts, access, clockOn(day));
    }

    private OccupancyCertificationService certificationOn(LocalDate day) {
        return new OccupancyCertificationService(contracts, snapshots, occupancy, access, checkouts, clockOn(day));
    }

    private BillingPeriodSnapshot billingPeriod(LocalDate start, LocalDate end) {
        var snapshot = new BillingPeriodSnapshot();
        snapshot.setContract(contract);
        snapshot.setPeriodNumber(1);
        snapshot.setPeriodStart(start);
        snapshot.setPeriodEndExclusive(end);
        snapshot.setOccupancyCertified(false);
        snapshot.setRentAmount(100L);
        snapshot.setTermsVersion(1);
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 1)).thenReturn(Optional.of(snapshot));
        return snapshot;
    }

    private void assertCertificationAndBillingCutoff(LocalDate today, LocalDate cutoff) {
        var snapshot = billingPeriod(START, NOMINAL_END);
        var tenant = new TenantProfile();
        tenant.setUserId(UUID.randomUUID());
        contract.setTenantProfile(tenant);
        var primary = new ContractOccupancyInterval();
        primary.setPrimary(true);
        primary.setOccupantId(tenant.getUserId());
        primary.setOccupiedFrom(START);
        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId)).thenReturn(List.of(primary));
        when(snapshots.save(snapshot)).thenReturn(snapshot);

        var owner = UUID.randomUUID();
        var controller = new OccupancyCertificationController(certificationOn(today));
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                owner.toString(), null, List.of(new SimpleGrantedAuthority("ROLE_OWNER"))));
        try {
            var result = controller.certify(contractId, 1, new CertifyOccupancyRequest(true, "Verified occupancy"));
            assertEquals(HttpStatus.OK, result.getStatusCode());
            var body = result.getBody();
            assertNotNull(body);
            assertEquals(contractId, body.contractId());
            assertEquals(1, body.periodNumber());
            assertEquals(START, body.periodStart());
            assertEquals(NOMINAL_END, body.periodEndExclusive());
            assertTrue(body.occupancyCertified());
            assertEquals(owner, snapshot.getCertifiedBy());
        } finally {
            SecurityContextHolder.clearContext();
        }

        when(contracts.findById(contractId)).thenReturn(Optional.of(contract));
        when(rooms.verifiedPropertyId(contract.getRoomId())).thenReturn(UUID.randomUUID());
        var context = new ContractBillingContextService(contracts, snapshots, occupancy, checkouts, access, rooms)
                .get(contractId, 1);
        assertEquals(cutoff, context.billableUntilExclusive());
        assertEquals(cutoff, context.occupants().getFirst().occupiedToExclusive());
    }

    private void recordHandover(LocalDate date, boolean used) {
        Instant handedOverAt = clockOn(date).instant();
        when(checkouts.saveAndFlush(any(CheckoutSettlement.class))).thenAnswer(invocation -> {
            CheckoutSettlement saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", checkoutId);
            ReflectionTestUtils.setField(saved, "createdAt", LocalDateTime.ofInstant(handedOverAt, ZoneOffset.UTC));
            return saved;
        });

        var result = checkoutOn(date).checkout(contractId, new CheckoutRequest(date, null, used));
        assertEquals(checkoutId, result.id());
        assertEquals(date, result.checkoutDate());
        assertEquals(used, result.usedRoomOnCheckoutDate());
        assertEquals(ContractStatus.ACTIVE, contract.getStatus());
        verifyNoInteractions(deposits);
        verify(contracts, never()).saveAndFlush(any());

        var saved = ArgumentCaptor.forClass(CheckoutSettlement.class);
        verify(checkouts).saveAndFlush(saved.capture());
        assertEquals(handedOverAt, saved.getValue().getHandedOverAt());
        assertEquals(date, saved.getValue().getCheckoutDate());
        assertEquals(used, saved.getValue().getUsedRoomOnCheckoutDate());
        when(checkouts.findByContract_Id(contractId)).thenReturn(Optional.of(saved.getValue()));
    }

    private void assertFinanceNotYetReady(LocalDate today) {
        var error = assertThrows(ContractConflictException.class, () -> completeOn(today));
        assertEquals("Checkout billing cutoff has not been reached", error.getMessage());
        assertEquals(ContractStatus.ACTIVE, contract.getStatus());
        verifyNoInteractions(balances, evidenceClients, jdbc);
        verify(contracts, never()).saveAndFlush(any());
    }

    private void stubFinanceEvidence(long additionalDue) {
        when(balances.getBalance(contractId)).thenReturn(new DepositBalanceResponse(
                contractId, 1, "VND", 0, 0, 0, 0, 0, List.of()));
        when(evidenceClients.getIfAvailable()).thenReturn(evidenceClient);
        var billing = new BillingSettlementVerificationResponse(settlementId, checkoutId, contractId,
                "READY_FOR_COMPLETION", 0L, 0L, 0L, additionalDue, 0L, List.of(), null, null, null);
        var payment = new PaymentSettlementVerificationResponse(settlementId, checkoutId, contractId,
                0L, 0L, "NOT_REQUIRED", "NOT_REQUIRED", List.of(), List.of(), VERIFIED_AT);
        when(evidenceClient.verifyForCompletion(settlementId)).thenReturn(
                new RentalFinanceCompletionEvidenceClient.VerifiedCompletion(billing, payment, true));
    }

    private FinanceOperationAckResponse assertFinanceCompletes(LocalDate today) {
        stubFinanceEvidence(0L);
        when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);
        when(operations.save(eq(operationId), eq(contractId), eq(settlementId), eq("FINANCE_COMPLETION"),
                anyString(), eq("COMPLETED"), isNull())).thenReturn(new FinanceOperationAckResponse(
                UUID.randomUUID(), operationId, settlementId, contractId, "COMPLETED", null, VERIFIED_AT));

        var ack = completeOn(today);
        assertEquals("COMPLETED", ack.status());
        assertEquals(ContractStatus.ENDED, contract.getStatus());
        verify(contracts).saveAndFlush(contract);
        verify(jdbc).update(contains("INSERT INTO rental_finance_completions"), any(Object[].class));
        verify(jdbc).update(contains("INSERT INTO rental_property_release_intents"), any(Object[].class));
        return ack;
    }

    private FinanceOperationAckResponse completeOn(LocalDate today) {
        try (var dates = mockStatic(LocalDate.class, CALLS_REAL_METHODS)) {
            dates.when(() -> LocalDate.now(VIETNAM)).thenReturn(today);
            return financeService.complete(contractId, settlementId, new FinanceCompletionRequest(operationId, checkoutId));
        }
    }

    private enum Rejection {
        BEFORE_START("Checkout date cannot precede contract start date"),
        CANCELLATION("Use contract cancellation when checking out on the start date without room usage");

        private final String message;

        Rejection(String message) {
            this.message = message;
        }
    }
}
