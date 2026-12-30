package com.rental.property.dto.request;

import com.rental.property.dto.GalleryPhoto;
import java.util.List;

public record CreatePropertyRequest(
        String name,
        String address,
        String description,
        String contactPhone,
        List<GalleryPhoto> photos
) {
    public CreatePropertyRequest(String name, String address, String description, String contactPhone) {
        this(name, address, description, contactPhone, null);
    }
}
