package com.rental.property.service;

import com.rental.property.dto.GalleryPhoto;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;

class GalleryImageCodecTest {
    static GalleryPhoto jpeg(String kind, int w, int h) throws Exception {
        var image = new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB);
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpeg", out);
        image.flush();
        return new GalleryPhoto(kind, GalleryImageCodec.PREFIX + Base64.getEncoder().encodeToString(out.toByteArray()));
    }
    @Test void validCoverAndRoomGallery() throws Exception {
        var cover = GalleryImageCodec.encode(List.of(jpeg("OVERVIEW",900,600)),true).getFirst();
        assertTrue(cover.full().length <= GalleryImageCodec.MAX_BYTES);
        assertTrue(cover.thumbnail().length <= 40*1024);
        var gallery = GalleryImageCodec.encode(List.of(jpeg("ROOM",1200,900),jpeg("BATHROOM",600,800)),false);
        assertEquals(List.of("ROOM","BATHROOM"),gallery.stream().map(GalleryImageCodec.Encoded::kind).toList());
    }
    @Test void rejectsExternalUrlSvgBadBase64AndWrongKind() {
        for (var p : List.of(new GalleryPhoto("ROOM","https://example.invalid/photo.jpg"),
                new GalleryPhoto("ROOM","data:image/svg+xml;base64,PHN2Zz4="),
                new GalleryPhoto("ROOM",GalleryImageCodec.PREFIX+"!!!"),
                new GalleryPhoto("OVERVIEW",GalleryImageCodec.PREFIX+"AAAA"))) {
            assertEquals(400,assertThrows(ResponseStatusException.class, () -> GalleryImageCodec.encode(List.of(p),false)).getStatusCode().value());
        }
    }
    @Test void rejectsExcessiveDimensionsAndCount() throws Exception {
        assertThrows(ResponseStatusException.class, () -> GalleryImageCodec.encode(List.of(jpeg("ROOM",1601,100)),false));
        assertThrows(ResponseStatusException.class, () -> GalleryImageCodec.encode(java.util.Collections.nCopies(7,new GalleryPhoto("ROOM","x")),false));
        assertThrows(ResponseStatusException.class, () -> GalleryImageCodec.encode(List.of(jpeg("OVERVIEW",100,100),jpeg("OVERVIEW",100,100)),true));
    }
    @Test void invalidReplacementDoesNotDeleteExistingImages() {
        var jdbc=mock(JdbcTemplate.class);
        var service=new PropertyGalleryService(jdbc);
        assertThrows(ResponseStatusException.class, () -> service.replaceRoom(UUID.randomUUID(), List.of(new GalleryPhoto("ROOM","bad"))));
        verifyNoInteractions(jdbc);
    }
    @Test void nullReplacementPreservesExistingPhotos() {
        var jdbc=mock(JdbcTemplate.class); var service=new PropertyGalleryService(jdbc);
        service.replaceProperty(UUID.randomUUID(),null); service.replaceRoom(UUID.randomUUID(),null);
        verifyNoInteractions(jdbc);
    }
}
