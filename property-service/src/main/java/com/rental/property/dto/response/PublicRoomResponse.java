package com.rental.property.dto.response;

import java.math.BigDecimal;
import java.util.UUID;

import com.rental.property.dto.GalleryPhoto;
import java.util.List;

public record PublicRoomResponse(
        UUID id,
        UUID propertyId,
        String propertyName,
        String code,
        String title,
        String description,
        Integer floorNumber,
        BigDecimal areaM2,
        Long monthlyRent,
        String contactPhone,
        String propertyAddress,
        GalleryPhoto coverPhoto, List<GalleryPhoto> photos
) {
    public PublicRoomResponse(UUID id, UUID propertyId, String propertyName, String code, String title, String description, Integer floorNumber, BigDecimal areaM2, Long monthlyRent, String contactPhone, String propertyAddress) {
        this(id, propertyId, propertyName, code, title, description, floorNumber, areaM2, monthlyRent, contactPhone, propertyAddress, null, null);
    }
}
