package com.rental.property.dto.response;

import com.rental.property.entity.ViewingStatus;
import java.time.LocalDateTime;
import java.util.UUID;

public record ViewingResponse(
        UUID id, UUID roomId, UUID propertyId,
        UUID customerId, UUID staffId,
        ViewingStatus status, LocalDateTime startAt, LocalDateTime endAt,
        String resultNotes, LocalDateTime createdAt, LocalDateTime updatedAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String customerName
) {
    public ViewingResponse(UUID id, UUID roomId, UUID propertyId, UUID customerId, UUID staffId,
                           ViewingStatus status, LocalDateTime startAt, LocalDateTime endAt,
                           String resultNotes, LocalDateTime createdAt, LocalDateTime updatedAt) {
        this(id, roomId, propertyId, customerId, staffId, status, startAt, endAt, resultNotes, createdAt, updatedAt, null);
    }

    public ViewingResponse withCustomerName(String name) {
        return name == null ? this : new ViewingResponse(id, roomId, propertyId, customerId, staffId, status,
                startAt, endAt, resultNotes, createdAt, updatedAt, name);
    }
}
