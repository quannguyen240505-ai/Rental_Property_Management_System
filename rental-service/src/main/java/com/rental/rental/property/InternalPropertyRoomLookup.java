
package com.rental.rental.property;

import java.util.List;
import java.util.UUID;

public interface InternalPropertyRoomLookup {

    List<UUID> getRoomIds(UUID propertyId);
}
