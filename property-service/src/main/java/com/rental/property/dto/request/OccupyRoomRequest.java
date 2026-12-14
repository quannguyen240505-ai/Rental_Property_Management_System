package com.rental.property.dto.request;

import java.util.UUID;

public record OccupyRoomRequest(UUID operationId, UUID contractId, UUID propertyId,
                                UUID occupancyId, UUID tenantUserId, UUID holdId) {}
