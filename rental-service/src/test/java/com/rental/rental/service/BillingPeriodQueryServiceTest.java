
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.BillingPeriodResponse;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;
import com.rental.rental.repository.CheckoutSettlementRepository;
import com.rental.rental.repository.RentalContractRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BillingPeriodQueryServiceTest {

    @Mock
    RentalContractRepository contracts;

    @Mock
    BillingPeriodSnapshotRepository snapshots;

    @Mock
    RentalContractAccessService access;

    @Mock
    CheckoutSettlementRepository settlements;

    BillingPeriodQueryService service;

    UUID contractId;
    RentalContract contract;

    @BeforeEach
    void setUp() {
        service = new BillingPeriodQueryService(
                contracts, snapshots, access, settlements);

        contractId = UUID.randomUUID();
        contract = new RentalContract();
        contract.setRoomId(UUID.randomUUID());
        contract.setStartDate(LocalDate.of(2026, 1, 1));
        contract.setEndDate(LocalDate.of(2027, 1, 1));
    }

    private BillingPeriodSnapshot period(
            int number, boolean certified) {

        BillingPeriodSnapshot snapshot =
                new BillingPeriodSnapshot();

        snapshot.setContract(contract);
        snapshot.setPeriodNumber(number);
        snapshot.setPeriodStart(
                LocalDate.of(2026, number, 1));
        snapshot.setPeriodEndExclusive(
                LocalDate.of(2026, number + 1, 1));
        snapshot.setRentAmount(2_000_000L);
        snapshot.setTermsVersion(1);
        snapshot.setOccupancyCertified(certified);

        return snapshot;
    }

    @Test
    void listsPersistedPeriodsInOrder() {
        when(contracts.findById(contractId))
                .thenReturn(Optional.of(contract));

        when(snapshots
                .findByContract_IdOrderByPeriodNumberAsc(contractId))
                .thenReturn(List.of(
                        period(1, true),
                        period(2, false)
                ));

        List<BillingPeriodResponse> result =
                service.list(contractId);

        assertEquals(2, result.size());
        assertEquals(1, result.get(0).periodNumber());
        assertEquals(2, result.get(1).periodNumber());
        assertEquals(contractId, result.get(0).contractId());
        assertEquals(2_000_000L, result.get(0).rentAmount());
        assertEquals(1, result.get(0).termsVersion());
        assertTrue(result.get(0).occupancyCertified());
        assertFalse(result.get(1).occupancyCertified());

        verify(access).requireContractAccess(contract);
    }

    @Test
    void reportsPeriodNotEndedFromServerDate() {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        contract.setStartDate(today);
        contract.setEndDate(today.plusMonths(2));
        var future = period(1, false);
        future.setPeriodStart(today);
        future.setPeriodEndExclusive(today.plusMonths(1));
        when(contracts.findById(contractId)).thenReturn(Optional.of(contract));
        when(snapshots.findByContract_IdOrderByPeriodNumberAsc(contractId)).thenReturn(List.of(future));

        assertEquals("PERIOD_NOT_ENDED", service.list(contractId).getFirst().certificationDateBlock());
    }

    @Test
    void rejectsAccessOutsidePropertyScope() {
        when(contracts.findById(contractId))
                .thenReturn(Optional.of(contract));

        doThrow(new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Outside property scope"))
                .when(access)
                .requireContractAccess(contract);

        ResponseStatusException exception =
                assertThrows(ResponseStatusException.class,
                        () -> service.list(contractId));

        assertEquals(HttpStatus.FORBIDDEN,
                exception.getStatusCode());

        verifyNoInteractions(snapshots);
    }

    @Test
    void missingContractReturnsErrorWithoutReadingSnapshots() {
        when(contracts.findById(contractId))
                .thenReturn(Optional.empty());

        assertThrows(RuntimeException.class,
                () -> service.list(contractId));

        verifyNoInteractions(access, snapshots);
    }

    @Test
    void existingContractWithoutPeriodsReturnsEmptyList() {
        when(contracts.findById(contractId))
                .thenReturn(Optional.of(contract));

        when(snapshots
                .findByContract_IdOrderByPeriodNumberAsc(contractId))
                .thenReturn(List.of());

        assertTrue(service.list(contractId).isEmpty());

        verify(access).requireContractAccess(contract);
    }
}
