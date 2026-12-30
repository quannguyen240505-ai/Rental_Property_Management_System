package com.rental.property.dto.response;

import java.time.Instant;
import java.util.UUID;
import com.rental.property.entity.RoomStatus;

public record RoomLifecycleAck(UUID operationId, UUID contractId, UUID propertyId, UUID roomId,
                               UUID occupancyId, RoomStatus roomStatus, Instant appliedAt) {}
