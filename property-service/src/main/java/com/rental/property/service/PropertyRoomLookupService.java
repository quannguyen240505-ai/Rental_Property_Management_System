package com.rental.property.service;

import com.rental.property.repository.PropertyRepository;
import com.rental.property.repository.RoomRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

/** Data lookup only. Do not expose this through HTTP without internal service authentication. */
@Service
public class PropertyRoomLookupService {
    private final PropertyRepository properties;
    private final RoomRepository rooms;

    public PropertyRoomLookupService(PropertyRepository properties, RoomRepository rooms) {
        this.properties = properties;
        this.rooms = rooms;
    }

    @Transactional(readOnly = true)
    public List<UUID> findRoomIds(UUID propertyId) {
        if (propertyId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Property ID is required");
        }
        if (!properties.existsById(propertyId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Property not found");
        }
        return rooms.findIdsByPropertyId(propertyId);
    }
}
