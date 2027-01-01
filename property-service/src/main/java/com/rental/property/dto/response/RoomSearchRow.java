package com.rental.property.dto.response;

import java.util.UUID;

public record RoomSearchRow(UUID roomId, String code, String title, String description,
                            String propertyName, String address) {}
