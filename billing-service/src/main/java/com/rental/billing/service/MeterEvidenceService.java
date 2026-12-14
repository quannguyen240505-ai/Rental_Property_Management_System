package com.rental.billing.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import com.rental.billing.dto.MeterReadingRequest;
import com.rental.billing.dto.MeterReadingResponse;
import com.rental.billing.repository.UtilityReadingRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.unit.DataSize;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
public class MeterEvidenceService {
    public static final String PREFIX = "/api/meter-readings/evidence/";
    private static final long MAX_PIXELS = 12_000_000L;
    private static final int MAX_SIDE = 6000;
    private static final long MAX_RASTER_BYTES = 48L * 1024 * 1024;
    private static final Logger LOG = LoggerFactory.getLogger(MeterEvidenceService.class);

    private final MeterReadingService readings;
    private final UtilityReadingRepository repository;
    private final MeterPropertyVerifier property;
    private final JdbcTemplate jdbc;
    private final Path root;
    private final long maxBytes;
    private final Semaphore imageWork = new Semaphore(1);

    public MeterEvidenceService(MeterReadingService readings, UtilityReadingRepository repository,
            MeterPropertyVerifier property, JdbcTemplate jdbc,
            @Value("${billing.evidence.directory:./billing-evidence}") String directory,
            @Value("${spring.servlet.multipart.max-file-size:5MB}") DataSize maxSize) {
        this.readings = readings;
        this.repository = repository;
        this.property = property;
        this.jdbc = jdbc;
        this.root = Path.of(directory).toAbsolutePath().normalize();
        this.maxBytes = maxSize.toBytes();
    }

    public record EvidenceImage(Resource resource, MediaType type) {}

    private enum Format {
        JPEG("jpg", MediaType.IMAGE_JPEG), PNG("png", MediaType.IMAGE_PNG);

        final String extension;
        final MediaType type;

        Format(String extension, MediaType type) {
            this.extension = extension;
            this.type = type;
        }
    }

    private record DecodedImage(java.awt.image.BufferedImage pixels, Format format) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public MeterReadingResponse create(MeterReadingRequest request, MultipartFile image, Authentication actor) {
        BillingAccess.staffOperator(actor);
        if (request.evidenceUrl() != null && !request.evidenceUrl().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "SUPPLY_IMAGE_ONLY");
        }
        String evidenceUrl = store(image);
        var withEvidence = new MeterReadingRequest(request.propertyId(), request.roomId(), request.billingPeriod(),
                request.utilityType(), request.previousReading(), request.currentReading(), request.meterReplaced(),
                request.meterReplacementReason(), evidenceUrl);
        return readings.create(withEvidence, actor);
    }

    String requestDigest(byte[] request, MultipartFile image) {
        validateSize(image);
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(request);
            try (var input = new DigestInputStream(image.getInputStream(), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException ex) {
            throw invalidImage();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    String store(MultipartFile image) {
        if (!imageWork.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "METER_EVIDENCE_BUSY");
        }
        try {
            var decoded = decode(image);
            try {
                UUID id = UUID.randomUUID();
                write(id, decoded);
                return PREFIX + id;
            } finally {
                decoded.pixels().flush();
            }
        } finally {
            imageWork.release();
        }
    }

    @Transactional(readOnly = true)
    public EvidenceImage read(UUID id, Authentication actor) {
        boolean staff = BillingAccess.staffOperator(actor);
        var reading = repository.findByEvidenceUrl(PREFIX + id);
        if (reading.isPresent()) {
            if (staff) {
                property.verify(reading.get().getRoomId(), reading.get().getPropertyId());
            }
        } else {
            var scope = jdbc.query("""
                    SELECT m.room_id, m.property_id FROM rental_meter_readings r
                    JOIN room_utility_meters m ON m.id = r.meter_id WHERE r.evidence_url = ?
                    """, (row, index) -> new String[] { row.getString("room_id"), row.getString("property_id") },
                    PREFIX + id).stream().findFirst()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "METER_EVIDENCE_NOT_FOUND"));
            property.verify(scope[0], scope[1]);
        }
        return storedImage(id);
    }

    void requireStored(String url) {
        try {
            storedImage(UUID.fromString(url.substring(PREFIX.length())));
        } catch (ResponseStatusException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "METER_EVIDENCE_MISSING");
        }
    }

    private EvidenceImage storedImage(UUID id) {
        for (Format format : Format.values()) {
            Path file = path(id, format);
            if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return new EvidenceImage(new FileSystemResource(file), format.type);
            }
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "METER_EVIDENCE_NOT_FOUND");
    }

    private void validateSize(MultipartFile image) {
        if (image.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "EMPTY_METER_IMAGE");
        }
        if (image.getSize() > maxBytes) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "METER_IMAGE_TOO_LARGE");
        }
    }

    private DecodedImage decode(MultipartFile image) {
        validateSize(image);
        try (InputStream stream = image.getInputStream();
                var input = new MemoryCacheImageInputStream(stream)) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw invalidImage();
            }
            var reader = readers.next();
            try {
                Format format = switch (reader.getFormatName().toLowerCase(java.util.Locale.ROOT)) {
                    case "jpeg" -> Format.JPEG;
                    case "png" -> Format.PNG;
                    default -> throw invalidImage();
                };
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                long count = (long) width * height;
                if (width < 1 || height < 1 || width > MAX_SIDE || height > MAX_SIDE || count > MAX_PIXELS) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "METER_IMAGE_DIMENSIONS_TOO_LARGE");
                }
                var types = reader.getImageTypes(0);
                if (!types.hasNext()) {
                    throw invalidImage();
                }
                var destination = types.next();
                var layout = destination.getSampleModel();
                long rasterBytes = count * layout.getNumDataElements()
                        * java.awt.image.DataBuffer.getDataTypeSize(layout.getDataType()) / Byte.SIZE;
                if (rasterBytes > MAX_RASTER_BYTES) {
                    throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "METER_IMAGE_DIMENSIONS_TOO_LARGE");
                }
                var parameters = reader.getDefaultReadParam();
                parameters.setDestinationType(destination);
                var pixels = reader.read(0, parameters);
                if (pixels == null) {
                    throw invalidImage();
                }
                return new DecodedImage(pixels, format);
            } finally {
                reader.dispose();
            }
        } catch (IOException | IllegalArgumentException ex) {
            throw invalidImage();
        }
    }

    private void write(UUID id, DecodedImage image) {
        Path target = path(id, image.format());
        try {
            Files.createDirectories(root);
            Files.createFile(target);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) {
                        try {
                            Files.deleteIfExists(target);
                        } catch (IOException ex) {
                            LOG.warn("Could not remove uncommitted meter evidence {}", id);
                        }
                    }
                }
            });
            // Re-encoding discards client filenames, metadata and trailing bytes.
            if (!ImageIO.write(image.pixels(), image.format().extension, target.toFile())) {
                throw invalidImage();
            }
            if (Files.size(target) > maxBytes) {
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "METER_IMAGE_TOO_LARGE");
            }
        } catch (IOException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "METER_EVIDENCE_STORAGE_UNAVAILABLE", ex);
        }
    }

    private Path path(UUID id, Format format) {
        return root.resolve(id + "." + format.extension);
    }

    private ResponseStatusException invalidImage() {
        return new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "INVALID_METER_IMAGE");
    }
}
