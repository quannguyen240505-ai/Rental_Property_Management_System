package com.rental.rental.property;
import java.time.Instant;
import java.util.UUID;
public record PropertyLifecycleAck(
        UUID operationId,
        UUID contractId,
        UUID propertyId,
        UUID roomId,
        UUID occupancyId,
        String roomStatus,
        Instant appliedAt
) {}
