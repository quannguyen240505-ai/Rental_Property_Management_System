package com.rental.property.dto.request;

import java.math.BigDecimal;

import com.rental.property.dto.GalleryPhoto;
import java.util.List;

public record UpdateRoomRequest(
        String code,
        String title,
        String description,
        Integer floorNumber,
        BigDecimal areaM2,
        Long monthlyRent,
        List<GalleryPhoto> photos
) {
    public UpdateRoomRequest(String code, String title, String description, Integer floorNumber, BigDecimal areaM2, Long monthlyRent) {
        this(code, title, description, floorNumber, areaM2, monthlyRent, null);
    }
}
