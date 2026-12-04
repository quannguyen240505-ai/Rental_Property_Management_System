package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.ContractBillingContextResponse;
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
    void includesPrimaryAndCoOccupantAndAnchorsMonthlyPeriod() {
        RentalContract c = contract();
        when(contracts.findById(contractId)).thenReturn(Optional.of(c));
        when(rooms.verifiedPropertyId(roomId)).thenReturn(propertyId);
        BillingPeriodSnapshot snapshot = new BillingPeriodSnapshot();
        snapshot.setPeriodNumber(2);
        snapshot.setRentAmount(2000000L);
        snapshot.setTermsVersion(3);
        snapshot.setOccupancyCertified(true);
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
}
