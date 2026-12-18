package com.rental.property.dto.request;

import java.util.UUID;

public record ReleaseRoomRequest(UUID operationId, UUID contractId, UUID propertyId, UUID occupancyId) {}
