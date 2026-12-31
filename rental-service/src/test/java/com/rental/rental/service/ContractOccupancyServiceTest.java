
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.*;
import com.rental.rental.repository.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
class ContractOccupancyServiceTest {

    @Mock
    RentalContractRepository contracts;

    @Mock
    ContractOccupancyIntervalRepository occupancy;

    @Mock
    BillingPeriodSnapshotRepository snapshots;

    @Mock
    RentalContractAccessService access;

    ContractOccupancyService service;

    UUID contractId;
    UUID tenantId;
    UUID roommateId;
    RentalContract contract;

    @BeforeEach
    void setUp() {
        service = new ContractOccupancyService(
                contracts, occupancy, snapshots, access);

        contractId = UUID.randomUUID();
        tenantId = UUID.randomUUID();
        roommateId = UUID.randomUUID();

        contract = new RentalContract();
        ReflectionTestUtils.setField(contract, "id", contractId);
        contract.setRoomId(UUID.randomUUID());
        contract.setStatus(ContractStatus.ACTIVE);
        contract.setStartDate(LocalDate.of(2026, 12, 1));
        contract.setEndDate(LocalDate.of(2027, 12, 1));

        TenantProfile tenant = new TenantProfile();
        tenant.setUserId(tenantId);
        contract.setTenantProfile(tenant);
    }

    private void mockContractFound() {
        when(contracts.findByIdForUpdate(contractId))
                .thenReturn(Optional.of(contract));
    }

    @Test
    void recordsPrimaryOccupantSuccessfully() {
        mockContractFound();

        LocalDate from = LocalDate.of(2026, 12, 10);

        service.record(contractId, tenantId, true, from, null);

        ArgumentCaptor<ContractOccupancyInterval> captor =
                ArgumentCaptor.forClass(
                        ContractOccupancyInterval.class);

        verify(occupancy).save(captor.capture());

        ContractOccupancyInterval saved = captor.getValue();

        assertSame(contract, saved.getContract());
        assertEquals(tenantId, saved.getOccupantId());
        assertTrue(saved.getPrimary());
        assertEquals(from, saved.getOccupiedFrom());
        assertNull(saved.getOccupiedToExclusive());

        verify(access).requireContractAccess(contract);
    }

    @Test
    void recordsCoOccupantSuccessfully() {
        mockContractFound();

        LocalDate from = LocalDate.of(2027, 1, 1);
        LocalDate to = LocalDate.of(2027, 3, 1);

        service.record(
                contractId, roommateId, false, from, to);

        ArgumentCaptor<ContractOccupancyInterval> captor =
                ArgumentCaptor.forClass(
                        ContractOccupancyInterval.class);

        verify(occupancy).save(captor.capture());

        ContractOccupancyInterval saved = captor.getValue();

        assertEquals(roommateId, saved.getOccupantId());
        assertFalse(saved.getPrimary());
        assertEquals(from, saved.getOccupiedFrom());
        assertEquals(to, saved.getOccupiedToExclusive());
    }

    @Test
    void rejectsOverlappingOccupancy() {
        mockContractFound();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setOccupantId(tenantId);
        existing.setPrimary(true);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 1));
        existing.setOccupiedToExclusive(
                LocalDate.of(2027, 2, 1));

        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(existing));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.record(
                        contractId,
                        tenantId,
                        true,
                        LocalDate.of(2027, 1, 1),
                        LocalDate.of(2027, 3, 1))
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        assertTrue(error.getReason().contains("Overlapping"));

        verify(occupancy, never()).save(any());
    }

    @Test
    void rejectsOccupancyOutsideContractDates() {
        mockContractFound();

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.record(
                        contractId,
                        tenantId,
                        true,
                        LocalDate.of(2026, 11, 30),
                        null)
        );

        assertEquals(
                HttpStatus.BAD_REQUEST,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }

    @Test
    void rejectsPrimaryOccupantIdentityMismatch() {
        mockContractFound();

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.record(
                        contractId,
                        roommateId,
                        true,
                        LocalDate.of(2026, 12, 10),
                        null)
        );

        assertEquals(
                HttpStatus.BAD_REQUEST,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }


    @Test
    void rejectsCertifiedOccupancyModification() {
        mockContractFound();

        BillingPeriodSnapshot certified =
                new BillingPeriodSnapshot();

        certified.setPeriodNumber(1);
        certified.setPeriodStart(LocalDate.of(2026, 12, 1));
        certified.setPeriodEndExclusive(
                LocalDate.of(2027, 1, 1));
        certified.setOccupancyCertified(true);

        when(snapshots
                .findByContract_IdAndOccupancyCertifiedTrue(
                        contractId))
                .thenReturn(List.of(certified));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.record(
                        contractId,
                        tenantId,
                        true,
                        LocalDate.of(2026, 12, 10),
                        LocalDate.of(2026, 12, 20))
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }


    @Test
    void rejectsDraftContract() {
        contract.setStatus(ContractStatus.DRAFT);
        mockContractFound();

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.record(
                        contractId,
                        tenantId,
                        true,
                        LocalDate.of(2026, 12, 10),
                        null)
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }

    @Test
    void rejectsUnauthorizedPropertyAccess() {
        mockContractFound();

        doThrow(new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Outside property scope"))
                .when(access).requireContractAccess(contract);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.record(
                        contractId,
                        tenantId,
                        true,
                        LocalDate.of(2026, 12, 10),
                        null)
        );

        assertEquals(
                HttpStatus.FORBIDDEN,
                error.getStatusCode());

        verifyNoInteractions(snapshots, occupancy);
    }

    @Test
    void allowsAdjacentOccupancyIntervals() {
        mockContractFound();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setOccupantId(tenantId);
        existing.setPrimary(true);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 1));
        existing.setOccupiedToExclusive(LocalDate.of(2027, 2, 1));

        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(existing));

        service.record(
                contractId,
                tenantId,
                true,
                LocalDate.of(2027, 2, 1),
                LocalDate.of(2027, 3, 1)
        );

        ArgumentCaptor<ContractOccupancyInterval> captor =
                ArgumentCaptor.forClass(ContractOccupancyInterval.class);

        verify(occupancy).save(captor.capture());

        assertEquals(
                LocalDate.of(2027, 2, 1),
                captor.getValue().getOccupiedFrom()
        );
    }

    @Test
    void rejectsOverlapWithOpenEndedInterval() {
        mockContractFound();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setOccupantId(tenantId);
        existing.setPrimary(true);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 1));
        existing.setOccupiedToExclusive(null);

        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(existing));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.record(
                        contractId,
                        tenantId,
                        true,
                        LocalDate.of(2027, 1, 1),
                        LocalDate.of(2027, 3, 1)
                )
        );

        assertEquals(HttpStatus.CONFLICT, error.getStatusCode());
        assertTrue(error.getReason().contains("Overlapping"));

        verify(occupancy, never()).save(any());
    }

    @Test
    void allowsOccupancyAfterCertifiedPeriod() {
        mockContractFound();

        BillingPeriodSnapshot certified =
                new BillingPeriodSnapshot();

        certified.setPeriodNumber(1);
        certified.setPeriodStart(LocalDate.of(2026, 12, 1));
        certified.setPeriodEndExclusive(
                LocalDate.of(2027, 1, 1));
        certified.setOccupancyCertified(true);

        when(snapshots
                .findByContract_IdAndOccupancyCertifiedTrue(
                        contractId))
                .thenReturn(List.of(certified));

        service.record(
                contractId,
                roommateId,
                false,
                LocalDate.of(2027, 1, 1),
                LocalDate.of(2027, 2, 1)
        );

        ArgumentCaptor<ContractOccupancyInterval> captor =
                ArgumentCaptor.forClass(
                        ContractOccupancyInterval.class);

        verify(occupancy).save(captor.capture());

        assertEquals(
                roommateId,
                captor.getValue().getOccupantId());

        assertEquals(
                LocalDate.of(2027, 1, 1),
                captor.getValue().getOccupiedFrom());
    }

    @Test
    void rejectsCertifiedPeriodWithMissingDates() {
        mockContractFound();

        BillingPeriodSnapshot certified =
                new BillingPeriodSnapshot();

        certified.setPeriodNumber(1);
        certified.setOccupancyCertified(true);

        when(snapshots
                .findByContract_IdAndOccupancyCertifiedTrue(
                        contractId))
                .thenReturn(List.of(certified));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.record(
                        contractId,
                        roommateId,
                        false,
                        LocalDate.of(2027, 2, 1),
                        LocalDate.of(2027, 3, 1))
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }

    @Test
    void closesOpenOccupancySuccessfully() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        ReflectionTestUtils.setField(
                existing, "id", intervalId);

        existing.setContract(contract);
        existing.setOccupantId(roommateId);
        existing.setPrimary(false);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 10));
        existing.setOccupiedToExclusive(null);

        when(occupancy.findById(intervalId))
                .thenReturn(Optional.of(existing));

        LocalDate end = LocalDate.of(2027, 2, 1);

        service.close(contractId, intervalId, end);

        assertEquals(
                end, existing.getOccupiedToExclusive());

        verify(occupancy).save(existing);
        verify(access).requireContractAccess(contract);
    }

    @Test
    void rejectsClosingAlreadyClosedInterval() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setContract(contract);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 10));
        existing.setOccupiedToExclusive(
                LocalDate.of(2027, 1, 1));

        when(occupancy.findById(intervalId))
                .thenReturn(Optional.of(existing));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.close(
                        contractId,
                        intervalId,
                        LocalDate.of(2027, 2, 1))
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }

    @Test
    void rejectsClosingInsideCertifiedPeriod() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setContract(contract);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 1));

        when(occupancy.findById(intervalId))
                .thenReturn(Optional.of(existing));

        BillingPeriodSnapshot certified =
                new BillingPeriodSnapshot();

        certified.setPeriodStart(LocalDate.of(2026, 12, 1));
        certified.setPeriodEndExclusive(
                LocalDate.of(2027, 1, 1));
        certified.setOccupancyCertified(true);

        when(snapshots
                .findByContract_IdAndOccupancyCertifiedTrue(
                        contractId))
                .thenReturn(List.of(certified));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.close(
                        contractId,
                        intervalId,
                        LocalDate.of(2026, 12, 20))
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }

    @Test
    void allowsClosingAfterCertifiedPeriod() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setContract(contract);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 1));

        when(occupancy.findById(intervalId))
                .thenReturn(Optional.of(existing));

        BillingPeriodSnapshot certified =
                new BillingPeriodSnapshot();

        certified.setPeriodStart(LocalDate.of(2026, 12, 1));
        certified.setPeriodEndExclusive(
                LocalDate.of(2027, 1, 1));
        certified.setOccupancyCertified(true);

        when(snapshots
                .findByContract_IdAndOccupancyCertifiedTrue(
                        contractId))
                .thenReturn(List.of(certified));

        LocalDate end = LocalDate.of(2027, 1, 1);

        service.close(contractId, intervalId, end);

        assertEquals(end, existing.getOccupiedToExclusive());

        verify(occupancy).save(existing);
    }

    @Test
    void rejectsClosingIntervalFromAnotherContract() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        RentalContract anotherContract = new RentalContract();
        ReflectionTestUtils.setField(
                anotherContract, "id", UUID.randomUUID());

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setContract(anotherContract);
        existing.setOccupiedFrom(
                LocalDate.of(2026, 12, 10));

        when(occupancy.findById(intervalId))
                .thenReturn(Optional.of(existing));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.close(
                        contractId,
                        intervalId,
                        LocalDate.of(2027, 2, 1))
        );

        assertEquals(
                HttpStatus.NOT_FOUND,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }

    @Test
    void rejectsClosingBeforeOccupancyStart() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setContract(contract);
        existing.setOccupiedFrom(
                LocalDate.of(2027, 2, 1));

        when(occupancy.findById(intervalId))
                .thenReturn(Optional.of(existing));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.close(
                        contractId,
                        intervalId,
                        LocalDate.of(2027, 1, 1))
        );

        assertEquals(
                HttpStatus.BAD_REQUEST,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }

    @Test
    void rejectsClosingOutsidePropertyScope() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        doThrow(new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Outside property scope"))
                .when(access)
                .requireContractAccess(contract);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.close(
                        contractId,
                        intervalId,
                        LocalDate.of(2027, 2, 1))
        );

        assertEquals(
                HttpStatus.FORBIDDEN,
                error.getStatusCode());

        verifyNoInteractions(occupancy, snapshots);
    }

    @Test
    void allowsClosingStrictlyAfterCertifiedPeriod() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setContract(contract);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 1));
        existing.setOccupiedToExclusive(null);

        when(occupancy.findById(intervalId))
                .thenReturn(Optional.of(existing));

        BillingPeriodSnapshot certified =
                new BillingPeriodSnapshot();

        certified.setPeriodStart(LocalDate.of(2026, 12, 1));
        certified.setPeriodEndExclusive(
                LocalDate.of(2027, 1, 1));
        certified.setOccupancyCertified(true);

        when(snapshots.findByContract_IdAndOccupancyCertifiedTrue(
                contractId))
                .thenReturn(List.of(certified));

        LocalDate closeDate = LocalDate.of(2027, 2, 1);

        service.close(contractId, intervalId, closeDate);

        assertEquals(
                closeDate,
                existing.getOccupiedToExclusive());

        verify(occupancy).save(existing);
    }

    @Test
    void rejectsCloseAffectingLaterCertifiedPeriod() {
        mockContractFound();

        UUID intervalId = UUID.randomUUID();

        ContractOccupancyInterval existing =
                new ContractOccupancyInterval();

        existing.setContract(contract);
        existing.setOccupiedFrom(LocalDate.of(2026, 12, 1));
        existing.setOccupiedToExclusive(null);

        when(occupancy.findById(intervalId))
                .thenReturn(Optional.of(existing));

        BillingPeriodSnapshot certified =
                new BillingPeriodSnapshot();

        certified.setPeriodStart(LocalDate.of(2027, 3, 1));
        certified.setPeriodEndExclusive(
                LocalDate.of(2027, 4, 1));
        certified.setOccupancyCertified(true);

        when(snapshots.findByContract_IdAndOccupancyCertifiedTrue(
                contractId))
                .thenReturn(List.of(certified));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.close(
                        contractId,
                        intervalId,
                        LocalDate.of(2027, 2, 1)));

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(occupancy, never()).save(any());
    }

    @Test
    void list_verifiesAccessAndReturnsOrderedIntervals() {
        ContractOccupancyInterval first = new ContractOccupancyInterval();
        first.setOccupantId(UUID.randomUUID());
        first.setPrimary(true);
        first.setOccupiedFrom(LocalDate.of(2026, 12, 1));

        when(contracts.findById(contractId)).thenReturn(Optional.of(contract));
        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId)).thenReturn(List.of(first));

        List<ContractOccupancyInterval> result = service.list(contractId);

        assertEquals(1, result.size());
        verify(access).requireContractAccess(contract);
        verify(occupancy).findByContract_IdOrderByOccupiedFromAsc(contractId);
    }

}
