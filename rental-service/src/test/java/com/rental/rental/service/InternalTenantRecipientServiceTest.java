
package com.rental.rental.service;

import com.rental.rental.entity.ContractStatus;
import com.rental.rental.property.InternalPropertyRoomLookup;
import com.rental.rental.repository.RentalContractRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternalTenantRecipientServiceTest {

    private InternalPropertyRoomLookup rooms;
    private RentalContractRepository contracts;
    private InternalTenantRecipientService service;

    private UUID propertyId;
    private LocalDate asOf;

    @BeforeEach
    void setUp() {
        rooms = mock(InternalPropertyRoomLookup.class);
        contracts = mock(RentalContractRepository.class);

        service = new InternalTenantRecipientService(
                rooms, contracts);

        propertyId = UUID.randomUUID();
        asOf = LocalDate.of(2026, 12, 15);
    }

    @Test
    void returnsEmptyWhenPropertyHasNoRooms() {
        when(rooms.getRoomIds(propertyId))
                .thenReturn(List.of());

        assertEquals(
                List.of(),
                service.findTenantUserIds(propertyId, asOf));

        verifyNoInteractions(contracts);
    }

    @Test
    void returnsDistinctSortedAuthUserIds() {
        UUID roomId = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();

        when(rooms.getRoomIds(propertyId))
                .thenReturn(List.of(roomId));

        when(contracts.findDistinctTenantUserIds(
                List.of(roomId),
                Set.of(ContractStatus.ACTIVE, ContractStatus.ENDED),
                asOf, false))
                .thenReturn(List.of(userB, userA, userB));

        List<UUID> result =
                service.findTenantUserIds(propertyId, asOf);

        assertEquals(
                List.of(userA, userB).stream().sorted().toList(),
                result);
    }

    @Test
    void rejectsMissingAsOf() {
        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.findTenantUserIds(propertyId, null));

        assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());

        verifyNoInteractions(rooms, contracts);
    }

    @Test
    void rejectsNullRoomList() {
        when(rooms.getRoomIds(propertyId))
                .thenReturn(null);

        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.findTenantUserIds(propertyId, asOf));

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                ex.getStatusCode());

        verifyNoInteractions(contracts);
    }

    @Test
    void propagatesPropertyNotFound() {
        when(rooms.getRoomIds(propertyId))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.NOT_FOUND));

        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.findTenantUserIds(propertyId, asOf));

        assertEquals(
                HttpStatus.NOT_FOUND,
                ex.getStatusCode());

        verifyNoInteractions(contracts);
    }

    @Test
    void unavailablePropertyFailsClosed() {
        when(rooms.getRoomIds(propertyId))
                .thenThrow(new ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE));

        ResponseStatusException ex = assertThrows(
                ResponseStatusException.class,
                () -> service.findTenantUserIds(propertyId, asOf));

        assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                ex.getStatusCode());

        verifyNoInteractions(contracts);
    }
}
