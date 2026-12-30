package com.rental.rental.property;
import java.util.UUID;
public record PropertyReleaseRequest(
        UUID operationId,
        UUID contractId,
        UUID propertyId,
        UUID occupancyId
) {}
