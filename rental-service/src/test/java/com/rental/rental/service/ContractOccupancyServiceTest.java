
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

        when(snapshots.existsByContract_IdAndOccupancyCertifiedTrue(
                contractId))
                .thenReturn(true);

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

}
