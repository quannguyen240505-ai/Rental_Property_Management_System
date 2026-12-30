package com.rental.property.service;

import com.rental.property.repository.PropertyRepository;
import com.rental.property.repository.RoomRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PropertyRoomLookupServiceTest {
    private final PropertyRepository properties = mock(PropertyRepository.class);
    private final RoomRepository rooms = mock(RoomRepository.class);
    private final PropertyRoomLookupService lookup = new PropertyRoomLookupService(properties, rooms);
    private final UUID propertyId = UUID.randomUUID();

    @Test void nullPropertyIsBadRequest() {
        var error = assertThrows(ResponseStatusException.class, () -> lookup.findRoomIds(null));
        assertEquals(400, error.getStatusCode().value());
        verifyNoInteractions(properties, rooms);
    }

    @Test void missingPropertyIsNotFoundWithoutRoomQuery() {
        when(properties.existsById(propertyId)).thenReturn(false);
        var error = assertThrows(ResponseStatusException.class, () -> lookup.findRoomIds(propertyId));
        assertEquals(404, error.getStatusCode().value());
        verifyNoInteractions(rooms);
    }

    @Test void existingEmptyPropertyReturnsEmptyList() {
        when(properties.existsById(propertyId)).thenReturn(true);
        when(rooms.findIdsByPropertyId(propertyId)).thenReturn(List.of());
        assertEquals(List.of(), lookup.findRoomIds(propertyId));
    }

    @Test void delegatesOnlyToRequestedPropertyProjection() {
        var ids = List.of(UUID.randomUUID(), UUID.randomUUID());
        when(properties.existsById(propertyId)).thenReturn(true);
        when(rooms.findIdsByPropertyId(propertyId)).thenReturn(ids);
        assertEquals(ids, lookup.findRoomIds(propertyId));
        verify(rooms).findIdsByPropertyId(propertyId);
        verifyNoMoreInteractions(rooms);
    }
}
