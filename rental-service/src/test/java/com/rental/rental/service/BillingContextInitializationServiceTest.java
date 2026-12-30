
package com.rental.rental.service;

import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.exception.ContractConflictException;
import com.rental.rental.repository.BillingPeriodSnapshotRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BillingContextInitializationServiceTest {

    @Mock
    BillingPeriodSnapshotRepository snapshots;

    BillingContextInitializationService service;

    RentalContract contract;
    UUID contractId;

    @BeforeEach
    void setUp() {
        service = new BillingContextInitializationService(snapshots);

        contractId = UUID.randomUUID();
        contract = new RentalContract();

        ReflectionTestUtils.setField(contract, "id", contractId);

        contract.setStartDate(LocalDate.of(2026, 1, 31));
        contract.setEndDate(LocalDate.of(2027, 1, 31));
        contract.setRentAmount(2_000_000L);
    }

    @Test
    void initializesFirstPeriodWithHistoricalRentAndAnchoredDates() {
        service.initializeFirstPeriod(contract);

        ArgumentCaptor<BillingPeriodSnapshot> captor =
                ArgumentCaptor.forClass(BillingPeriodSnapshot.class);

        verify(snapshots).save(captor.capture());

        BillingPeriodSnapshot saved = captor.getValue();

        assertSame(contract, saved.getContract());
        assertEquals(1, saved.getPeriodNumber());
        assertEquals(2_000_000L, saved.getRentAmount());
        assertEquals(1, saved.getTermsVersion());

        assertEquals(
                LocalDate.of(2026, 1, 31),
                saved.getPeriodStart()
        );

        assertEquals(
                LocalDate.of(2026, 2, 28),
                saved.getPeriodEndExclusive()
        );

        assertFalse(saved.getOccupancyCertified());
    }

    @Test
    void rejectsDuplicateFirstPeriod() {
        when(snapshots.findByContract_IdAndPeriodNumber(contractId, 1))
                .thenReturn(Optional.of(new BillingPeriodSnapshot()));

        assertThrows(
                ContractConflictException.class,
                () -> service.initializeFirstPeriod(contract)
        );

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsMissingRent() {
        contract.setRentAmount(null);

        assertThrows(
                ContractConflictException.class,
                () -> service.initializeFirstPeriod(contract)
        );

        verifyNoInteractions(snapshots);
    }

    @Test
    void rejectsInvalidContractDates() {
        contract.setEndDate(LocalDate.of(2026, 1, 30));

        assertThrows(
                ContractConflictException.class,
                () -> service.initializeFirstPeriod(contract)
        );

        verifyNoInteractions(snapshots);
    }
}
