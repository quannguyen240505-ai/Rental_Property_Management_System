package com.rental.property.dto.response;

import java.time.LocalDateTime;
import java.util.UUID;

import com.rental.property.dto.GalleryPhoto;
import java.util.List;

public record PropertyResponse(
        UUID id,
        String name,
        String address,
        String description,
        String contactPhone,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        GalleryPhoto coverPhoto, List<UUID> assignedStaffIds, Long roomCount, Long availableCount, Long publicCount
) {
    public PropertyResponse(UUID id, String name, String address, String description, String contactPhone, LocalDateTime createdAt, LocalDateTime updatedAt) {
        this(id, name, address, description, contactPhone, createdAt, updatedAt, null, null, null, null, null);
    }
}
