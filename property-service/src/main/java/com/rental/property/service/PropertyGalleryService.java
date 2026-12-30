package com.rental.property.service;

import com.rental.property.dto.GalleryPhoto;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PropertyGalleryService {
    private final JdbcTemplate jdbc;
    public PropertyGalleryService(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    public record PropertySummary(GalleryPhoto cover, List<UUID> staffIds, long total, long available, long published) { }

    // Called under the same property/room row lock and transaction as the business write.
    // null = preserve; explicit [] = remove. All images validated before DELETE.
    @Transactional(propagation = Propagation.MANDATORY)
    public void replaceProperty(UUID id, List<GalleryPhoto> photos) { replace(id, photos, true); }
    @Transactional(propagation = Propagation.MANDATORY)
    public void replaceRoom(UUID id, List<GalleryPhoto> photos) { replace(id, photos, false); }
    private void replace(UUID id, List<GalleryPhoto> photos, boolean property) {
        if (photos == null) return;
        var validated = GalleryImageCodec.encode(photos, property);
        String table = property ? "property_gallery_images" : "room_gallery_images";
        String fk = property ? "property_id" : "room_id";
        jdbc.update("DELETE FROM " + table + " WHERE " + fk + "=UUID_TO_BIN(?)", id.toString());
        for (int i = 0; i < validated.size(); i++) {
            var p = validated.get(i);
            jdbc.update("INSERT INTO " + table + " (" + fk + ", position_no, kind, image_data, thumbnail_data) VALUES (UUID_TO_BIN(?),?,?,?,?)",
                    id.toString(), i, p.kind(), p.full(), p.thumbnail());
        }
    }
    private GalleryPhoto cover(UUID id, boolean property, boolean full) {
        String table = property ? "property_gallery_images" : "room_gallery_images";
        String fk = property ? "property_id" : "room_id";
        String column = full ? "image_data" : "thumbnail_data";
        return jdbc.query("SELECT kind," + column + " FROM " + table + " WHERE " + fk + "=UUID_TO_BIN(?) AND position_no=0",
                (rs, n) -> new GalleryPhoto(rs.getString(1), GalleryImageCodec.dataUrl(rs.getBytes(2))), id.toString())
                .stream().findFirst().orElse(null);
    }
    public PropertySummary propertySummary(UUID id, boolean full) {
        List<UUID> staff = jdbc.query("SELECT BIN_TO_UUID(staff_id) FROM staff_property_assignments WHERE property_id=UUID_TO_BIN(?) ORDER BY staff_id",
                (rs,n) -> UUID.fromString(rs.getString(1)), id.toString());
        long[] counts = jdbc.queryForObject("SELECT COUNT(*), COALESCE(SUM(status='AVAILABLE'),0), COALESCE(SUM(status='AVAILABLE' AND published=1),0) FROM rooms WHERE property_id=UUID_TO_BIN(?)",
                (rs,n) -> new long[]{rs.getLong(1),rs.getLong(2),rs.getLong(3)}, id.toString());
        return new PropertySummary(cover(id,true,full), staff, counts[0],counts[1],counts[2]);
    }
    public GalleryPhoto roomCover(UUID id) { return cover(id,false,false); }
    public List<GalleryPhoto> roomPhotos(UUID id) {
        return jdbc.query("SELECT kind,image_data FROM room_gallery_images WHERE room_id=UUID_TO_BIN(?) ORDER BY position_no",
                (rs,n) -> new GalleryPhoto(rs.getString(1), GalleryImageCodec.dataUrl(rs.getBytes(2))), id.toString());
    }
}
