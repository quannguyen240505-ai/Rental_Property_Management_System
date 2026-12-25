package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.ContractBillingContextResponse;
import com.rental.rental.entity.*;
import com.rental.rental.repository.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ContractBillingContextServiceTest {
    @Mock RentalContractRepository contracts;
    @Mock BillingPeriodSnapshotRepository snapshots;
    @Mock ContractOccupancyIntervalRepository occupancy;
    @Mock CheckoutSettlementRepository settlements;
    @Mock RentalContractAccessService access;
    @Mock BillingContextRoomClient rooms;

    ContractBillingContextService service;
    UUID contractId = UUID.randomUUID();
    UUID roomId = UUID.randomUUID();
    UUID propertyId = UUID.randomUUID();
    UUID tenantId = UUID.randomUUID();

    @BeforeEach
    void init() {
        service = new ContractBillingContextService(contracts, snapshots, occupancy, settlements, access, rooms);
    }

    private RentalContract contract() {
        RentalContract c = new RentalContract();
        ReflectionTestUtils.setField(c, "id", contractId);
        RentalContract result = c;
        result.setRoomId(roomId);
        result.setStatus(ContractStatus.ACTIVE);
        result.setStartDate(LocalDate.of(2026, 1, 31));
        result.setEndDate(LocalDate.of(2026, 12, 31));
        TenantProfile t = new TenantProfile();
        t.setUserId(tenantId);
        result.setTenantProfile(t);
        return result;
    }

    @Test
    void doesNotExposeTenantIdentityBeforeRoomAuthorization() {
        RentalContract c = contract();
        when(contracts.findById(contractId)).thenReturn(Optional.of(c));
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "Outside property scope"))
                .when(access).requireContractAccess(c);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.get(contractId, 1));
        assertEquals(403, ex.getStatusCode().value());
        verifyNoInteractions(snapshots, occupancy, rooms);
    }

    @Test
    void rejectsMissingTermsInsteadOfUsingCurrentRent() {
        RentalContract c = contract();
        when(contracts.findById(contractId)).thenReturn(Optional.of(c));
        when(rooms.verifiedPropertyId(roomId)).thenReturn(propertyId);
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 1))
                .thenReturn(Optional.empty());

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> service.get(contractId, 1));
        assertEquals(409, ex.getStatusCode().value());
        verifyNoInteractions(occupancy);
    }

    @Test
    void preservesOldSnapshotAfterExtensionAndContinuesPeriodNumbering() {
        RentalContract c = contract();
        // Only the contract end changes on extension. The original anchor stays fixed.
        c.setEndDate(LocalDate.of(2027, 6, 30));
        when(contracts.findById(contractId)).thenReturn(Optional.of(c));
        when(rooms.verifiedPropertyId(roomId)).thenReturn(propertyId);

        BillingPeriodSnapshot oldTerms = new BillingPeriodSnapshot();
        oldTerms.setPeriodNumber(2);
        oldTerms.setRentAmount(2_000_000L);
        oldTerms.setTermsVersion(1);
        oldTerms.setOccupancyCertified(true);
        oldTerms.setPeriodStart(BillingPeriodCalendar.boundary(c.getStartDate(), 1L));
        oldTerms.setPeriodEndExclusive(BillingPeriodCalendar.boundary(c.getStartDate(), 2L));
        BillingPeriodSnapshot newTerms = new BillingPeriodSnapshot();
        newTerms.setPeriodNumber(13);
        newTerms.setRentAmount(2_500_000L);
        newTerms.setTermsVersion(2);
        newTerms.setOccupancyCertified(true);
        newTerms.setPeriodStart(BillingPeriodCalendar.boundary(c.getStartDate(), 12L));
        newTerms.setPeriodEndExclusive(BillingPeriodCalendar.boundary(c.getStartDate(), 13L));
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 2))
                .thenReturn(Optional.of(oldTerms));
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 13))
                .thenReturn(Optional.of(newTerms));
        when(settlements.findByContract_Id(contractId)).thenReturn(Optional.empty());

        ContractOccupancyInterval primary = new ContractOccupancyInterval();
        primary.setOccupantId(tenantId);
        primary.setPrimary(true);
        primary.setOccupiedFrom(c.getStartDate());
        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId))
                .thenReturn(List.of(primary));

        ContractBillingContextResponse historic = service.get(contractId, 2);
        ContractBillingContextResponse extended = service.get(contractId, 13);
        assertEquals(2_000_000L, historic.rentAmount());
        assertEquals(1, historic.termsVersion());
        assertEquals(LocalDate.of(2026, 2, 28), historic.periodStart());
        assertEquals(LocalDate.of(2026, 3, 31), historic.periodEndExclusive());
        assertEquals(2_500_000L, extended.rentAmount());
        assertEquals(2, extended.termsVersion());
        assertEquals(13, extended.periodNumber());
        assertEquals(LocalDate.of(2027, 1, 31), extended.periodStart());
        assertEquals(LocalDate.of(2027, 2, 28), extended.periodEndExclusive());
        assertEquals(tenantId, historic.occupants().get(0).occupantId());
        assertEquals(tenantId, extended.occupants().get(0).occupantId());
        verify(snapshots).findByContract_IdAndPeriodNumber(contractId, 2);
        verify(snapshots).findByContract_IdAndPeriodNumber(contractId, 13);
    }

    @Test
    void rejectsOverlappingHistoryRatherThanDoubleCounting() {
        RentalContract c = contract();
        when(contracts.findById(contractId)).thenReturn(Optional.of(c));
        when(rooms.verifiedPropertyId(roomId)).thenReturn(propertyId);
        BillingPeriodSnapshot snapshot = new BillingPeriodSnapshot();
        snapshot.setRentAmount(2_000_000L);
        snapshot.setTermsVersion(1);
        snapshot.setOccupancyCertified(true);
        snapshot.setPeriodNumber(2);
        snapshot.setPeriodStart(BillingPeriodCalendar.boundary(c.getStartDate(), 1L));
        snapshot.setPeriodEndExclusive(BillingPeriodCalendar.boundary(c.getStartDate(), 2L));
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 2))
                .thenReturn(Optional.of(snapshot));
        when(settlements.findByContract_Id(contractId)).thenReturn(Optional.empty());

        ContractOccupancyInterval first = new ContractOccupancyInterval();
        first.setOccupantId(tenantId);
        first.setPrimary(true);
        first.setOccupiedFrom(LocalDate.of(2026, 1, 31));
        first.setOccupiedToExclusive(LocalDate.of(2026, 3, 15));
        ContractOccupancyInterval overlap = new ContractOccupancyInterval();
        overlap.setOccupantId(tenantId);
        overlap.setPrimary(true);
        overlap.setOccupiedFrom(LocalDate.of(2026, 3, 1));
        overlap.setOccupiedToExclusive(LocalDate.of(2026, 4, 1));
        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId))
                .thenReturn(List.of(first, overlap));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.get(contractId, 2));
        assertEquals(409, error.getStatusCode().value());
        assertTrue(error.getReason().contains("Overlapping"));
    }

    @Test
    void rejectsMissingHistoricalPeriodDates() {
        RentalContract c = contract();
        when(contracts.findById(contractId)).thenReturn(Optional.of(c));
        when(rooms.verifiedPropertyId(roomId)).thenReturn(propertyId);
        BillingPeriodSnapshot snapshot = new BillingPeriodSnapshot();
        snapshot.setPeriodNumber(2);
        snapshot.setRentAmount(2_000_000L);
        snapshot.setTermsVersion(1);
        snapshot.setOccupancyCertified(true);
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 2))
                .thenReturn(Optional.of(snapshot));

        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> service.get(contractId, 2));
        assertEquals(409, error.getStatusCode().value());
        assertTrue(error.getReason().contains("period dates are missing"));
        verifyNoInteractions(occupancy, settlements);
    }

    @Test
    void includesPrimaryAndCoOccupantAndAnchorsMonthlyPeriod() {
        RentalContract c = contract();
        when(contracts.findById(contractId)).thenReturn(Optional.of(c));
        when(rooms.verifiedPropertyId(roomId)).thenReturn(propertyId);
        BillingPeriodSnapshot snapshot = new BillingPeriodSnapshot();
        snapshot.setPeriodNumber(2);
        snapshot.setRentAmount(2000000L);
        snapshot.setTermsVersion(3);
        snapshot.setOccupancyCertified(true);
        snapshot.setPeriodStart(BillingPeriodCalendar.boundary(c.getStartDate(), 1L));
        snapshot.setPeriodEndExclusive(BillingPeriodCalendar.boundary(c.getStartDate(), 2L));
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 2))
                .thenReturn(Optional.of(snapshot));
        when(settlements.findByContract_Id(contractId)).thenReturn(Optional.empty());
        UUID primary = UUID.randomUUID();
        UUID roommate = UUID.randomUUID();
        ContractOccupancyInterval first = new ContractOccupancyInterval();
        first.setOccupantId(primary);
        first.setPrimary(true);
        first.setOccupiedFrom(LocalDate.of(2026, 1, 31));
        ContractOccupancyInterval second = new ContractOccupancyInterval();
        second.setOccupantId(roommate);
        second.setPrimary(false);
        second.setOccupiedFrom(LocalDate.of(2026, 2, 10));
        second.setOccupiedToExclusive(LocalDate.of(2026, 3, 5));
        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId))
                .thenReturn(List.of(first, second));

        ContractBillingContextResponse result = service.get(contractId, 2);
        assertEquals(propertyId, result.propertyId());
        assertEquals(tenantId, result.tenantUserId());
        assertEquals(LocalDate.of(2026, 2, 28), result.periodStart());
        assertEquals(LocalDate.of(2026, 3, 31), result.periodEndExclusive());
        assertEquals(2_000_000L, result.rentAmount());
        assertEquals(3, result.termsVersion());
        assertEquals(2, result.occupants().size());
        assertEquals(LocalDate.of(2026, 2, 28), result.occupants().get(1).occupiedFrom());
    }
    private ContractBillingContextResponse earlyCheckoutContext(Boolean used, LocalDate date) {
        return checkoutContext(contract(), used, date);
    }

    private ContractBillingContextResponse checkoutContext(RentalContract c, Boolean used, LocalDate date) {
        c.setStatus(ContractStatus.ENDED);
        when(contracts.findById(contractId)).thenReturn(Optional.of(c));
        when(rooms.verifiedPropertyId(roomId)).thenReturn(propertyId);
        BillingPeriodSnapshot snapshot = new BillingPeriodSnapshot();
        snapshot.setPeriodNumber(1);
        snapshot.setPeriodStart(LocalDate.of(2026, 1, 31));
        snapshot.setPeriodEndExclusive(LocalDate.of(2026, 2, 28));
        snapshot.setRentAmount(2_000_000L);
        snapshot.setTermsVersion(1);
        snapshot.setOccupancyCertified(true);
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 1))
                .thenReturn(Optional.of(snapshot));
        CheckoutSettlement checkout = new CheckoutSettlement();
        checkout.setCheckoutDate(date);
        checkout.setUsedRoomOnCheckoutDate(used);
        when(settlements.findByContract_Id(contractId)).thenReturn(Optional.of(checkout));
        if (used != null && date.isAfter(snapshot.getPeriodStart())) {
            ContractOccupancyInterval primary = new ContractOccupancyInterval();
            primary.setOccupantId(tenantId);
            primary.setPrimary(true);
            primary.setOccupiedFrom(snapshot.getPeriodStart());
            when(occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId))
                    .thenReturn(List.of(primary));
        }
        return service.get(contractId, 1);
    }

    @Test
    void earlyCheckoutUsedDayIncludesCheckoutDate() {
        var context = earlyCheckoutContext(true, LocalDate.of(2026, 2, 10));
        assertEquals(LocalDate.of(2026, 2, 11), context.billableUntilExclusive());
        assertEquals(LocalDate.of(2026, 2, 11), context.occupants().get(0).occupiedToExclusive());
    }

    @Test
    void earlyCheckoutUnusedDayExcludesCheckoutDate() {
        var context = earlyCheckoutContext(false, LocalDate.of(2026, 2, 10));
        assertEquals(LocalDate.of(2026, 2, 10), context.billableUntilExclusive());
    }

    @Test
    void earlyCheckoutLegacyUnknownUsageFailsClosed() {
        var error = assertThrows(ResponseStatusException.class,
                () -> earlyCheckoutContext(null, LocalDate.of(2026, 2, 10)));
        assertEquals(409, error.getStatusCode().value());
    }

    @ParameterizedTest
    @CsvSource({"2026-02-20, false", "2026-02-20, true", "2026-02-21, false", "2026-02-21, true"})
    void capsBillingAtContractEndEvenWhenCheckoutRecordsALaterEffectiveEnd(LocalDate date, boolean used) {
        RentalContract contract = contract();
        LocalDate end = LocalDate.of(2026, 2, 20);
        contract.setEndDate(end);

        var context = checkoutContext(contract, used, date);

        assertEquals(end, context.billableUntilExclusive());
        assertEquals(end, context.occupants().get(0).occupiedToExclusive());
    }

    @Test
    void checkoutAtPeriodStartWithoutUsageHasNoBillableDays() {
        var error = assertThrows(ResponseStatusException.class,
                () -> earlyCheckoutContext(false, LocalDate.of(2026, 1, 31)));
        assertEquals(409, error.getStatusCode().value());
        assertTrue(error.getReason().contains("no billable days"));
    }
    @Test
    void preservesHistoricalApplicableFees() {
        RentalContract c = contract();
        when(contracts.findById(contractId))
                .thenReturn(Optional.of(c));
        when(rooms.verifiedPropertyId(roomId))
                .thenReturn(propertyId);
        BillingPeriodSnapshot historical =
                new BillingPeriodSnapshot();
        historical.setContract(c);
        historical.setPeriodNumber(1);
        historical.setRentAmount(2_000_000L);
        historical.setTermsVersion(1);
        historical.setOccupancyCertified(true);
        historical.setPeriodStart(c.getStartDate());
        historical.setPeriodEndExclusive(
                BillingPeriodCalendar.boundary(
                        c.getStartDate(), 1L));
        historical.captureApplicableFees(c);
        when(snapshots.findByContract_IdAndPeriodNumber(
                contractId, 1))
                .thenReturn(Optional.of(historical));
        when(settlements.findByContract_Id(contractId))
                .thenReturn(Optional.empty());
        ContractOccupancyInterval primary =
                new ContractOccupancyInterval();
        primary.setOccupantId(tenantId);
        primary.setPrimary(true);
        primary.setOccupiedFrom(c.getStartDate());
        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(primary));
        ContractBillingContextResponse before =
                service.get(contractId, 1);
        assertNull(before.applicableFees());
        assertEquals("UNSPECIFIED",
                before.applicableFeesStatus());
        assertEquals(0L, before.applicableFeesVersion());
        assertNull(before.applicableFeesFingerprint());
        c.confirmApplicableFees(
                List.of("WATER", "ELECTRICITY"),
                UUID.randomUUID(),
                java.time.LocalDateTime.of(
                        2026, 12, 19, 12, 0));
        ContractBillingContextResponse after =
                service.get(contractId, 1);
        assertEquals(before, after);
        assertNull(after.applicableFees());
        assertEquals("UNSPECIFIED",
                after.applicableFeesStatus());
        BillingPeriodSnapshot next =
                new BillingPeriodSnapshot();
        next.setContract(c);
        next.setPeriodNumber(2);
        next.setRentAmount(2_000_000L);
        next.setTermsVersion(1);
        next.setOccupancyCertified(true);
        next.setPeriodStart(
                BillingPeriodCalendar.boundary(
                        c.getStartDate(), 1L));
        next.setPeriodEndExclusive(
                BillingPeriodCalendar.boundary(
                        c.getStartDate(), 2L));
        next.captureApplicableFees(c);
        when(snapshots.findByContract_IdAndPeriodNumber(
                contractId, 2))
                .thenReturn(Optional.of(next));
        ContractBillingContextResponse future =
                service.get(contractId, 2);
        assertEquals(
                List.of("ELECTRICITY", "WATER"),
                future.applicableFees());
        assertEquals("CONFIRMED",
                future.applicableFeesStatus());
        assertEquals(1L,
                future.applicableFeesVersion());
        assertEquals(c.getApplicableFeesFingerprint(),
                future.applicableFeesFingerprint());
        assertEquals(before, service.get(contractId, 1));
    }}
