package com.rental.property.dto.request;

import java.math.BigDecimal;
import java.util.UUID;

import com.rental.property.dto.GalleryPhoto;
import java.util.List;

public record CreateRoomRequest(
        UUID propertyId,
        String code,
        String title,
        String description,
        Integer floorNumber,
        BigDecimal areaM2,
        Long monthlyRent,
        List<GalleryPhoto> photos
) {
    public CreateRoomRequest(UUID propertyId, String code, String title, String description, Integer floorNumber, BigDecimal areaM2, Long monthlyRent) {
        this(propertyId, code, title, description, floorNumber, areaM2, monthlyRent, null);
    }
}
