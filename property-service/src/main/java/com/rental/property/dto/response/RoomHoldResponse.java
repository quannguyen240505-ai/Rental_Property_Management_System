package com.rental.property.dto.response;

import com.rental.property.entity.RoomHoldStatus;
import com.rental.property.entity.RoomStatus;
import java.time.LocalDateTime;
import java.util.UUID;

public record RoomHoldResponse(
        UUID id,
        UUID viewingId,
        UUID roomId,
        UUID propertyId,
        UUID customerId,
        UUID createdBy,
        String receiptReference,
        LocalDateTime expiresAt,
        RoomHoldStatus status,
        RoomStatus roomStatus,
        UUID approvedBy,
        LocalDateTime approvedAt,
        String verificationReference,
        UUID closedBy,
        LocalDateTime closedAt,
        String depositResolutionReference,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String customerName
) {
    public RoomHoldResponse(UUID id, UUID viewingId, UUID roomId, UUID propertyId, UUID customerId,
                            UUID createdBy, String receiptReference, LocalDateTime expiresAt,
                            RoomHoldStatus status, RoomStatus roomStatus, UUID approvedBy,
                            LocalDateTime approvedAt, String verificationReference, UUID closedBy,
                            LocalDateTime closedAt, String depositResolutionReference,
                            LocalDateTime createdAt, LocalDateTime updatedAt) {
        this(id, viewingId, roomId, propertyId, customerId, createdBy, receiptReference, expiresAt, status,
                roomStatus, approvedBy, approvedAt, verificationReference, closedBy, closedAt,
                depositResolutionReference, createdAt, updatedAt, null);
    }

    public RoomHoldResponse withCustomerName(String name) {
        return name == null ? this : new RoomHoldResponse(id, viewingId, roomId, propertyId, customerId,
                createdBy, receiptReference, expiresAt, status, roomStatus, approvedBy, approvedAt,
                verificationReference, closedBy, closedAt, depositResolutionReference, createdAt, updatedAt, name);
    }
}
