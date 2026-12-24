package com.rental.billing;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import javax.imageio.ImageIO;
import com.rental.billing.dto.MeterReadingRequest;
import com.rental.billing.entity.UtilityType;
import com.rental.billing.service.MeterEvidenceService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class MeterEvidenceMySqlIT extends MySqlIntegrationTestSupport {
    private static final Path STORAGE = makeStorage();

    @Autowired private MeterEvidenceService evidence;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry properties) {
        properties.add("billing.evidence.directory", STORAGE::toString);
        properties.add("spring.servlet.multipart.max-file-size", () -> "1KB");
    }

    @Test void validImageIsLinkedAndOnlyOneFileSurvivesDuplicate() throws IOException {
        long before = files();
        var saved = evidence.create(reading(), image("jpg"), owner);
        UUID id = UUID.fromString(saved.evidenceUrl().substring(MeterEvidenceService.PREFIX.length()));
        var stored = evidence.read(id, owner);
        assertEquals("image/jpeg", stored.type().toString());
        assertEquals(id + ".jpg", stored.resource().getFilename());
        assertEquals(2, ImageIO.read(stored.resource().getFile()).getWidth());
        var error = assertThrows(ResponseStatusException.class, () -> evidence.create(reading(), image("jpg"), owner));
        assertEquals(409, error.getStatusCode().value());
        assertEquals(before + 1, files());
        assertEquals(1, count("SELECT COUNT(*) FROM utility_readings WHERE room_id=?", roomId));
    }

    @Test void invalidEmptyAndOversizeImagesWriteNothing() throws IOException {
        long before = files();
        assertRejected(415, new byte[]{60, 104, 116, 109, 108, 62});
        assertRejected(400, new byte[0]);
        assertRejected(413, new byte[1025]);
        assertEquals(before, files());
        assertEquals(0, count("SELECT COUNT(*) FROM utility_readings WHERE room_id=?", roomId));
    }

    @Test void rollbackRemovesOnlyTheNewImage() throws IOException {
        long before = files();
        UUID id = newTransaction().execute(transaction -> {
            try {
                var saved = evidence.create(reading(), image("png"), owner);
                transaction.setRollbackOnly();
                return UUID.fromString(saved.evidenceUrl().substring(MeterEvidenceService.PREFIX.length()));
            } catch (IOException ex) {
                throw new AssertionError(ex);
            }
        });
        assertEquals(before, files());
        assertEquals(0, count("SELECT COUNT(*) FROM utility_readings WHERE room_id=?", roomId));
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> evidence.read(id, owner)).getStatusCode().value());
    }

    @Test void rejectsLongThinImageBeforeDecodingAndWriting() throws IOException {
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(6001, 1, BufferedImage.TYPE_INT_RGB), "png", out));
        assertTrue(out.size() < 1024);
        long before = files();
        assertRejected(413, out.toByteArray());
        assertEquals(before, files());
        assertEquals(0, count("SELECT COUNT(*) FROM utility_readings WHERE room_id=?", roomId));
    }

    private void assertRejected(int status, byte[] content) {
        var fake = new MockMultipartFile("image", "claimed.png", "image/png", content);
        assertEquals(status, assertThrows(ResponseStatusException.class,
                () -> evidence.create(reading(), fake, owner)).getStatusCode().value());
    }

    private MeterReadingRequest reading() {
        return new MeterReadingRequest(propertyId, roomId, "2027-01", UtilityType.WATER,
                4L, 7L, false, null, null);
    }

    private MockMultipartFile image(String format) throws IOException {
        var out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), format, out));
        return new MockMultipartFile("image", "../../malicious.html", "text/html", out.toByteArray());
    }

    private long files() throws IOException {
        try (var files = Files.list(STORAGE)) {
            return files.count();
        }
    }

    private static Path makeStorage() {
        try {
            return Files.createTempDirectory("soa_qa_meter_evidence_");
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
