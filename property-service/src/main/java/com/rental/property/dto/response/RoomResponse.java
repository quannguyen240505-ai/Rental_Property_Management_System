package com.rental.property.dto.response;

import com.rental.property.entity.RoomStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import com.rental.property.dto.GalleryPhoto;
import java.util.List;

public record RoomResponse(
        UUID id,
        UUID propertyId,
        String code,
        String title,
        String description,
        Integer floorNumber,
        BigDecimal areaM2,
        Long monthlyRent,
        RoomStatus status,
        Boolean published,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        GalleryPhoto coverPhoto, List<GalleryPhoto> photos
) {
    public RoomResponse(UUID id, UUID propertyId, String code, String title, String description, Integer floorNumber, BigDecimal areaM2, Long monthlyRent, RoomStatus status, Boolean published, LocalDateTime createdAt, LocalDateTime updatedAt) {
        this(id, propertyId, code, title, description, floorNumber, areaM2, monthlyRent, status, published, createdAt, updatedAt, null, null);
    }
}
