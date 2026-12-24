package com.rental.rental.property;
import java.util.UUID;
public record PropertyOccupyRequest(
        UUID operationId,
        UUID contractId,
        UUID propertyId,
        UUID occupancyId,
        UUID tenantUserId,
        UUID holdId
) {}
