
package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.*;
import com.rental.rental.repository.*;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.junit.jupiter.api.AfterEach;

import java.util.List;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OccupancyCertificationServiceTest {

    @Mock
    RentalContractRepository contracts;

    @Mock
    BillingPeriodSnapshotRepository snapshots;

    @Mock
    ContractOccupancyIntervalRepository occupancy;

    @Mock
    RentalContractAccessService access;

    @Mock CheckoutSettlementRepository settlements;
    OccupancyCertificationService service;

    UUID contractId;
    UUID tenantId;
    RentalContract contract;
    BillingPeriodSnapshot snapshot;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @BeforeEach
    void setUp() {

        Clock fixedClock = Clock.fixed(
                Instant.parse("2027-01-02T00:00:00Z"),
                ZoneOffset.UTC
        );

        service = new OccupancyCertificationService(
                contracts,
                snapshots,
                occupancy,
                access,
                settlements,
                fixedClock
        );

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        UUID.randomUUID().toString(),
                        null,
                        List.of(new SimpleGrantedAuthority("ROLE_OWNER"))
                )
        );

        contractId = UUID.randomUUID();
        tenantId = UUID.randomUUID();

        contract = new RentalContract();

        ReflectionTestUtils.setField(
                contract, "id", contractId);

        contract.setRoomId(UUID.randomUUID());
        contract.setStatus(ContractStatus.ACTIVE);
        contract.setStartDate(LocalDate.of(2026, 12, 1));
        contract.setEndDate(LocalDate.of(2027, 12, 1));

        TenantProfile tenant = new TenantProfile();
        tenant.setUserId(tenantId);
        contract.setTenantProfile(tenant);

        snapshot = new BillingPeriodSnapshot();
        snapshot.setContract(contract);
        snapshot.setPeriodNumber(1);
        snapshot.setPeriodStart(LocalDate.of(2026, 12, 1));
        snapshot.setPeriodEndExclusive(
                LocalDate.of(2027, 1, 1));
        snapshot.setOccupancyCertified(false);
    }

    private void mockContract() {
        when(contracts.findByIdForUpdate(contractId))
                .thenReturn(Optional.of(contract));
    }

    private void mockSnapshot() {
        when(snapshots.findByContract_IdAndPeriodNumber(
                contractId, 1))
                .thenReturn(Optional.of(snapshot));
    }

    private ContractOccupancyInterval primaryInterval(
            LocalDate from, LocalDate to) {

        ContractOccupancyInterval interval =
                new ContractOccupancyInterval();

        interval.setContract(contract);
        interval.setOccupantId(tenantId);
        interval.setPrimary(true);
        interval.setOccupiedFrom(from);
        interval.setOccupiedToExclusive(to);

        return interval;
    }

    @Test
    void certifiesValidOccupancySuccessfully() {
        mockContract();
        mockSnapshot();

        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(primaryInterval(
                        LocalDate.of(2026, 12, 1),
                        LocalDate.of(2027, 1, 1))));

        when(snapshots.save(snapshot)).thenReturn(snapshot);

        BillingPeriodSnapshot result =
                service.certify(contractId, 1, true, "Verified occupancy records");

        assertTrue(result.getOccupancyCertified());

        verify(snapshots).save(snapshot);
        verify(access).requireContractAccess(contract);
    }

    @Test
    void rejectsCertificationWithoutConfirmation() {
        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(
                        contractId,
                        1,
                        false,
                        "Verified occupancy records"
                ));

        assertEquals(
                HttpStatus.BAD_REQUEST,
                error.getStatusCode());

        verifyNoInteractions(
                contracts, snapshots, occupancy, access);
    }

    @Test
    void rejectsAlreadyCertifiedPeriod() {
        mockContract();
        mockSnapshot();

        snapshot.setOccupancyCertified(true);

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(contractId, 1, true, "Verified occupancy records"));

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(snapshots, never()).save(any());
        verifyNoInteractions(occupancy);
    }

    @Test
    void rejectsMissingOccupancyHistory() {
        mockContract();
        mockSnapshot();

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(contractId, 1, true, "Verified occupancy records"));

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsMissingPrimaryOccupant() {
        mockContract();
        mockSnapshot();

        ContractOccupancyInterval roommate =
                new ContractOccupancyInterval();

        roommate.setContract(contract);
        roommate.setOccupantId(UUID.randomUUID());
        roommate.setPrimary(false);
        roommate.setOccupiedFrom(
                LocalDate.of(2026, 12, 1));

        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(roommate));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(contractId, 1, true, "Verified occupancy records"));

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsOverlappingIntervals() {
        mockContract();
        mockSnapshot();

        ContractOccupancyInterval first = primaryInterval(
                LocalDate.of(2026, 12, 1),
                LocalDate.of(2026, 12, 20));

        ContractOccupancyInterval second = primaryInterval(
                LocalDate.of(2026, 12, 15),
                LocalDate.of(2027, 1, 1));

        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(first, second));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(contractId, 1, true, "Verified occupancy records"));

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verify(snapshots, never()).save(any());
    }

    @Test
    void rejectsInvalidBillingPeriodDates() {
        mockContract();
        mockSnapshot();

        snapshot.setPeriodEndExclusive(
                LocalDate.of(2026, 12, 1));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(contractId, 1, true, "Verified occupancy records"));

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        verifyNoInteractions(occupancy);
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
                () -> service.certify(contractId, 1, true, "Verified occupancy records"));

        assertEquals(
                HttpStatus.FORBIDDEN,
                error.getStatusCode());

        verifyNoInteractions(snapshots, occupancy);
    }

    @Test
    void rejectsCertificationBeforePeriodEnds() {
        mockContract();
        mockSnapshot();

        snapshot.setPeriodEndExclusive(
                LocalDate.of(2027, 2, 1));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(contractId, 1, true, "Verified occupancy records")
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        assertTrue(error.getReason()
                .contains("has not ended"));

        verifyNoInteractions(occupancy);
        verify(snapshots, never()).save(any());
    }

    @Test
    void certificationRecordsAuthenticatedOwnerAndAudit() {
        mockContract();
        mockSnapshot();

        UUID ownerId = UUID.randomUUID();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        ownerId.toString(),
                        null,
                        List.of(new SimpleGrantedAuthority("ROLE_OWNER"))
                )
        );

        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(primaryInterval(
                        LocalDate.of(2026, 12, 1),
                        LocalDate.of(2027, 1, 1))));

        when(snapshots.save(snapshot)).thenReturn(snapshot);

        BillingPeriodSnapshot saved = service.certify(
                contractId,
                1,
                true,
                "  Verified against actual occupancy records  "
        );

        assertTrue(saved.getOccupancyCertified());
        assertEquals(ownerId, saved.getCertifiedBy());
        assertEquals(
                java.time.LocalDateTime.of(
                        2027, 1, 2, 0, 0),
                saved.getCertifiedAt());
        assertEquals(
                "Verified against actual occupancy records",
                saved.getCertificationNote());

        verify(snapshots).save(snapshot);
    }

    @Test
    void rejectsBlankCertificationNote() {
        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(
                        contractId, 1, true, "   ")
        );

        assertEquals(
                HttpStatus.BAD_REQUEST,
                error.getStatusCode());

        verifyNoInteractions(
                contracts, snapshots, occupancy, access);
    }

    @Test
    void rejectsRecertificationWithoutChangingExistingAudit() {
        mockContract();
        mockSnapshot();

        UUID originalOwner = UUID.randomUUID();

        java.time.LocalDateTime originalTime =
                java.time.LocalDateTime.of(
                        2027, 1, 1, 10, 30);

        snapshot.setOccupancyCertified(true);
        snapshot.setCertifiedBy(originalOwner);
        snapshot.setCertifiedAt(originalTime);
        snapshot.setCertificationNote("Original verification");

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(
                        contractId,
                        1,
                        true,
                        "Modified verification")
        );

        assertEquals(
                HttpStatus.CONFLICT,
                error.getStatusCode());

        assertTrue(snapshot.getOccupancyCertified());
        assertEquals(originalOwner, snapshot.getCertifiedBy());
        assertEquals(originalTime, snapshot.getCertifiedAt());
        assertEquals(
                "Original verification",
                snapshot.getCertificationNote());

        verify(snapshots, never()).save(any());
        verifyNoInteractions(occupancy);
    }

    @Test
    void rejectsStaffCertificationWithoutSavingAudit() {
        mockContract();
        mockSnapshot();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        UUID.randomUUID().toString(),
                        null,
                        List.of(
                                new SimpleGrantedAuthority("ROLE_STAFF")
                        )
                )
        );

        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(
                contractId))
                .thenReturn(List.of(primaryInterval(
                        LocalDate.of(2026, 12, 1),
                        LocalDate.of(2027, 1, 1))));

        ResponseStatusException error = assertThrows(
                ResponseStatusException.class,
                () -> service.certify(
                        contractId,
                        1,
                        true,
                        "Verified occupancy records")
        );

        assertEquals(
                HttpStatus.FORBIDDEN,
                error.getStatusCode());

        assertFalse(snapshot.getOccupancyCertified());
        assertNull(snapshot.getCertifiedBy());
        assertNull(snapshot.getCertifiedAt());
        assertNull(snapshot.getCertificationNote());

        verify(snapshots, never()).save(any());
    }

    @Test
    void certifiesCompletedEarlyCheckoutBeforeFullPeriodEnd() {
        mockContract();
        mockSnapshot();
        contract.setStatus(ContractStatus.ENDED);
        snapshot.setPeriodEndExclusive(LocalDate.of(2027, 2, 1));
        CheckoutSettlement checkout = new CheckoutSettlement();
        checkout.setCheckoutDate(LocalDate.of(2026, 12, 20));
        checkout.setUsedRoomOnCheckoutDate(false);
        when(settlements.findByContract_Id(contractId)).thenReturn(Optional.of(checkout));
        when(occupancy.findByContract_IdOrderByOccupiedFromAsc(contractId))
                .thenReturn(List.of(primaryInterval(
                        LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 20))));
        when(snapshots.save(snapshot)).thenReturn(snapshot);
        var certified = service.certify(contractId, 1, true, "Early checkout verified");
        assertTrue(certified.getOccupancyCertified());
    }

    @Test
    void refusesEarlyCheckoutCertificationWhenEffectiveEndIsFuture() {
        mockContract();
        mockSnapshot();
        contract.setStatus(ContractStatus.ENDED);
        snapshot.setPeriodEndExclusive(LocalDate.of(2027, 2, 1));
        CheckoutSettlement checkout = new CheckoutSettlement();
        checkout.setCheckoutDate(LocalDate.of(2027, 1, 10));
        checkout.setUsedRoomOnCheckoutDate(true);
        when(settlements.findByContract_Id(contractId)).thenReturn(Optional.of(checkout));
        var error = assertThrows(ResponseStatusException.class,
                () -> service.certify(contractId, 1, true, "Too soon"));
        assertEquals(409, error.getStatusCode().value());
        verify(snapshots, never()).save(any());
    }

    @Test
    void refusesEarlyCheckoutCertificationWhenUsageIsUnknown() {
        mockContract();
        mockSnapshot();
        contract.setStatus(ContractStatus.ENDED);
        snapshot.setPeriodEndExclusive(LocalDate.of(2027, 2, 1));
        CheckoutSettlement checkout = new CheckoutSettlement();
        checkout.setCheckoutDate(LocalDate.of(2026, 12, 20));
        when(settlements.findByContract_Id(contractId)).thenReturn(Optional.of(checkout));
        var error = assertThrows(ResponseStatusException.class,
                () -> service.certify(contractId, 1, true, "Legacy record"));
        assertEquals(409, error.getStatusCode().value());
        verify(snapshots, never()).save(any());
    }
}
