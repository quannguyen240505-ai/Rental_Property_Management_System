-- Additive migration: apply after Viewing Notification V11 and before Lifecycle V12.
-- The gallery is independent of occupancy, pricing and room holds.
CREATE TABLE property_gallery_images (
    property_id BINARY(16) NOT NULL,
    position_no INT NOT NULL,
    kind VARCHAR(24) NOT NULL,
    image_data MEDIUMBLOB NOT NULL,
    thumbnail_data MEDIUMBLOB NOT NULL,
    PRIMARY KEY (property_id, position_no),
    CONSTRAINT fk_property_gallery_property FOREIGN KEY (property_id) REFERENCES properties(id) ON DELETE CASCADE,
    CONSTRAINT chk_property_gallery_position CHECK (position_no = 0),
    CONSTRAINT chk_property_gallery_kind CHECK (kind = 'OVERVIEW')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE room_gallery_images (
    room_id BINARY(16) NOT NULL,
    position_no INT NOT NULL,
    kind VARCHAR(24) NOT NULL,
    image_data MEDIUMBLOB NOT NULL,
    thumbnail_data MEDIUMBLOB NOT NULL,
    PRIMARY KEY (room_id, position_no),
    CONSTRAINT fk_room_gallery_room FOREIGN KEY (room_id) REFERENCES rooms(id) ON DELETE CASCADE,
    CONSTRAINT chk_room_gallery_position CHECK (position_no >= 0 AND position_no < 6),
    CONSTRAINT chk_room_gallery_kind CHECK (kind IN ('ROOM','BATHROOM','KITCHEN','BALCONY','OTHER'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
