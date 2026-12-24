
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
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BillingPeriodCreationServiceTest {

    @Mock
    RentalContractRepository contracts;

    @Mock
    BillingPeriodSnapshotRepository snapshots;

    @Mock
    RentalContractAccessService access;

    BillingPeriodCreationService service;

    UUID contractId;
    RentalContract contract;

    @BeforeEach
    void setUp() {
        service = new BillingPeriodCreationService(
                contracts, snapshots, access);

        contractId = UUID.randomUUID();

        contract = new RentalContract();

        ReflectionTestUtils.setField(
                contract, "id", contractId);

        contract.setRoomId(UUID.randomUUID());
        contract.setStatus(ContractStatus.ACTIVE);
        contract.setStartDate(LocalDate.of(2026, 1, 31));
        contract.setEndDate(LocalDate.of(2027, 1, 31));
        contract.setRentAmount(2_000_000L);
    }

    private void mockContract() {
        when(contracts.findByIdForUpdate(contractId))
                .thenReturn(Optional.of(contract));
    }

    private BillingPeriodSnapshot previousPeriod(
            int number,
            long rent,
            int version) {

        BillingPeriodSnapshot previous =
                new BillingPeriodSnapshot();

        previous.setContract(contract);
        previous.setPeriodNumber(number);
        previous.setPeriodStart(
                BillingPeriodCalendar.boundary(
                        contract.getStartDate(), number - 1L));
        previous.setPeriodEndExclusive(
                BillingPeriodCalendar.boundary(
                        contract.getStartDate(), number));
        previous.setRentAmount(rent);
        previous.setTermsVersion(version);
        previous.setOccupancyCertified(false);

        return previous;
    }


    private void mockPrevious(
            int number, long rent, int version) {

        // The next period does not exist yet.
        when(snapshots.findByContract_IdAndPeriodNumber(
                contractId, number + 1))
                .thenReturn(Optional.empty());

        // The previous period already exists.
        when(snapshots.findByContract_IdAndPeriodNumber(
                contractId, number))
                .thenReturn(Optional.of(
                        previousPeriod(number, rent, version)));
    }

    @Test
    void createsSecondPeriodWithAnchoredDates() {
        mockContract();
        mockPrevious(1, 2_000_000L, 1);

        service.createNextPeriod(
                contractId, 2, 2_000_000L, 1);

        ArgumentCaptor<BillingPeriodSnapshot> captor =
                ArgumentCaptor.forClass(
                        BillingPeriodSnapshot.class);

        verify(snapshots).save(captor.capture());

        BillingPeriodSnapshot saved = captor.getValue();

        assertEquals(2, saved.getPeriodNumber());
        assertEquals(
                LocalDate.of(2026, 2, 28),
                saved.getPeriodStart());
        assertEquals(
                LocalDate.of(2026, 3, 31),
                saved.getPeriodEndExclusive());
        assertEquals(2_000_000L, saved.getRentAmount());
        assertEquals(1, saved.getTermsVersion());
        assertFalse(saved.getOccupancyCertified());
    }

    @Test
    void createsThirdPeriodRestoringOriginalAnchor() {
        mockContract();
        mockPrevious(2, 2_000_000L, 1);

        service.createNextPeriod(
                contractId, 3, 2_000_000L, 1);

        ArgumentCaptor<BillingPeriodSnapshot> captor =
                ArgumentCaptor.forClass(
                        BillingPeriodSnapshot.class);

        verify(snapshots).save(captor.capture());

        assertEquals(
                LocalDate.of(2026, 3, 31),
                captor.getValue().getPeriodStart());

        assertEquals(
                LocalDate.of(2026, 4, 30),
                captor.getValue().getPeriodEndExclusive());
    }

    @Test
    void rejectsRentChangeWithoutVersionIncrease() {
        mockContract();
        mockPrevious(1, 2_000_000L, 1);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(
                        contractId, 2, 2_500_000L, 1)
        );

        assertEquals(
                HttpStatus.CONFLICT, error.getStatusCode());

        verify(snapshots, never()).save(any());
    }


    @Test
    void rejectsUnapprovedRentAndTermsVersionChange() {
        mockContract();
        mockPrevious(1, 2_000_000L, 1);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(
                        contractId,
                        2,
                        2_500_000L,
                        2)
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        assertTrue(error.getReason()
                .contains("approved amendment"));

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsSkippedTermsVersion() {
        mockContract();
        mockPrevious(1, 2_000_000L, 1);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(
                        contractId, 2, 3_000_000L, 4)
        );

        assertEquals(
                HttpStatus.CONFLICT, error.getStatusCode());

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsMissingPreviousPeriod() {
        mockContract();

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(
                        contractId, 2, 2_000_000L, 1)
        );

        assertEquals(
                HttpStatus.CONFLICT, error.getStatusCode());

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsDuplicatePeriod() {
        mockContract();

        when(snapshots.findByContract_IdAndPeriodNumber(
                contractId, 2))
                .thenReturn(Optional.of(
                        new BillingPeriodSnapshot()));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(
                        contractId, 2, 2_000_000L, 1)
        );

        assertEquals(
                HttpStatus.CONFLICT, error.getStatusCode());

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsPeriodOutsideContractTerm() {
        contract.setEndDate(
                LocalDate.of(2026, 2, 15));

        mockContract();

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(
                        contractId, 2, 2_000_000L, 1)
        );

        assertEquals(
                HttpStatus.CONFLICT, error.getStatusCode());

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsUnauthorizedPropertyAccess() {
        mockContract();

        doThrow(new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Outside property scope"))
                .when(access).requireContractAccess(contract);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(
                        contractId, 2, 2_000_000L, 1)
        );

        assertEquals(
                HttpStatus.FORBIDDEN, error.getStatusCode());

        verifyNoInteractions(snapshots);
    }

    @Test
    void createsNextPeriodUsingPersistedTerms() {
        mockContract();
        mockPrevious(1, 2_000_000L, 1);

        service.createNextPeriod(contractId, 2);

        ArgumentCaptor<BillingPeriodSnapshot> captor =
                ArgumentCaptor.forClass(
                        BillingPeriodSnapshot.class);

        verify(snapshots).save(captor.capture());

        BillingPeriodSnapshot saved = captor.getValue();

        assertEquals(2, saved.getPeriodNumber());
        assertEquals(2_000_000L, saved.getRentAmount());
        assertEquals(1, saved.getTermsVersion());
        assertFalse(saved.getOccupancyCertified());
        verify(contracts, times(1))
                .findByIdForUpdate(contractId);

        verify(access, times(1))
                .requireContractAccess(contract);
    }

    @Test
    void rejectsMissingContractWithoutSavingPeriod() {
        when(contracts.findByIdForUpdate(contractId))
                .thenReturn(Optional.empty());

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.createNextPeriod(contractId, 2)
        );

        assertEquals(
                HttpStatus.NOT_FOUND,
                error.getStatusCode());

        verifyNoInteractions(snapshots, access);
    }

}
