package com.rental.property.service;

import com.rental.property.dto.GalleryPhoto;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** No external URLs, SVG, files on disk or untrusted metadata are accepted. */
final class GalleryImageCodec {
    static final int MAX_BYTES = 256 * 1024;
    static final String PREFIX = "data:image/jpeg;base64,";
    record Encoded(String kind, byte[] full, byte[] thumbnail) { }
    private GalleryImageCodec() { }

    static List<Encoded> encode(List<GalleryPhoto> photos, boolean property) {
        if (photos == null) throw invalid("photos required");
        if (photos.size() > (property ? 1 : 6)) throw invalid("Too many photos");
        Set<String> allowed = property ? Set.of("OVERVIEW") : Set.of("ROOM", "BATHROOM", "KITCHEN", "BALCONY", "OTHER");
        return photos.stream().map(photo -> {
            if (photo == null || photo.kind() == null || !allowed.contains(photo.kind())) throw invalid("Invalid photo kind");
            return encodeOne(photo);
        }).toList();
    }
    private static Encoded encodeOne(GalleryPhoto photo) {
        String src = photo.src();
        if (src == null || !src.startsWith(PREFIX) || src.length() > PREFIX.length() + ((MAX_BYTES + 2) / 3) * 4) {
            throw invalid("Expected bounded JPEG data URL");
        }
        try {
            byte[] data = Base64.getDecoder().decode(src.substring(PREFIX.length()));
            if (data.length < 4 || data.length > MAX_BYTES || (data[0] & 255) != 255 || (data[1] & 255) != 216) throw invalid("Invalid JPEG");
            BufferedImage decoded;
            try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(data))) {
                var readers = ImageIO.getImageReaders(stream);
                if (!readers.hasNext()) throw invalid("Invalid JPEG");
                var reader = readers.next();
                try {
                    if (!"JPEG".equalsIgnoreCase(reader.getFormatName())) throw invalid("JPEG required");
                    reader.setInput(stream, true, true);
                    int w = reader.getWidth(0), h = reader.getHeight(0);
                    if (w <= 0 || h <= 0 || w > 1600 || h > 1600 || (long)w*h > 2_560_000L) throw invalid("Image dimensions exceed limit");
                    decoded = reader.read(0);
                } finally { reader.dispose(); }
            }
            if (decoded == null) throw invalid("Invalid JPEG");
            try {
                return new Encoded(photo.kind(), jpeg(decoded, 1200, MAX_BYTES), jpeg(decoded, 420, 40 * 1024));
            } finally { decoded.flush(); }
        } catch (IOException | IllegalArgumentException ex) {
            throw invalid("Invalid JPEG image");
        }
    }
    private static byte[] jpeg(BufferedImage source, int maxSide, int limit) throws IOException {
        double scale = Math.min(1.0, (double)maxSide / Math.max(source.getWidth(), source.getHeight()));
        var image = new BufferedImage(Math.max(1, (int)Math.round(source.getWidth()*scale)),
                Math.max(1, (int)Math.round(source.getHeight()*scale)), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(source, 0, 0, image.getWidth(), image.getHeight(), null);
        } finally { g.dispose(); }
        try {
            for (float q : new float[]{0.82f, 0.65f, 0.48f, 0.30f}) {
                var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
                var bytes = new ByteArrayOutputStream();
                try (var stream = new MemoryCacheImageOutputStream(bytes)) {
                    writer.setOutput(stream);
                    var p = writer.getDefaultWriteParam();
                    p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                    p.setCompressionQuality(q);
                    writer.write(null, new IIOImage(image, null, null), p);
                    stream.flush();
                } finally { writer.dispose(); }
                if (bytes.size() <= limit) return bytes.toByteArray();
            }
        } finally { image.flush(); }
        throw invalid("Image exceeds size limit after compression");
    }
    static String dataUrl(byte[] bytes) { return PREFIX + Base64.getEncoder().encodeToString(bytes); }
    private static ResponseStatusException invalid(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
