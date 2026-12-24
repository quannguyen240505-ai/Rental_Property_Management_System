package com.rental.rental.property;
import java.util.UUID;
public interface PropertyLifecycleClient {
    PropertyLifecycleAck occupy(
            UUID roomId,
            PropertyOccupyRequest request
    );
    PropertyLifecycleAck release(
            UUID roomId,
            PropertyReleaseRequest request
    );
}
