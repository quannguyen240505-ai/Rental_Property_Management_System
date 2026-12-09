
package com.rental.rental.property;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@Component
public class UnavailableInternalPropertyRoomLookup
        implements InternalPropertyRoomLookup {

    @Override
    public List<UUID> getRoomIds(UUID propertyId) {
        throw new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Internal Property room lookup is not configured");
    }
}
