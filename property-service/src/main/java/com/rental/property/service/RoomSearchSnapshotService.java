package com.rental.property.service;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.regex.Pattern;

import com.rental.property.dto.response.RoomSearchRow;
import com.rental.property.repository.RoomRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class RoomSearchSnapshotService {
    private static final int MAX_ROOMS = 5000;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final byte[] PREFIX = "{\"rooms\":[".getBytes(StandardCharsets.UTF_8);
    private static final byte[] SUFFIX = "]}".getBytes(StandardCharsets.UTF_8);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    // Defense in depth for public free text. Names and other unlabeled private content still need source review.
    private static final Pattern PRIVATE_LINE = Pattern.compile(
            "(?iu)^.*\\b(?:điện thoại|sđt|sdt|zalo|email|liên hệ|contact|phone|khách thuê|người thuê|họ tên|"
            + "chủ trọ|chủ nhà|owner|tenant|cccd|cmnd|hợp đồng|đặt cọc|thanh toán|tài khoản|giá thuê|diện tích)\\s*[:=–-].*$");
    private static final Pattern PRIVATE_VALUE = Pattern.compile(
            "(?iu)https?://[^\\s]+|www\\.[^\\s]+|(?<![\\p{L}\\d._%+\\-])[\\p{L}\\d._%+\\-]{1,64}@[\\p{L}\\d.\\-]{1,253}\\.[\\p{L}]{2,63}"
            + "|(?<!\\d)\\+?\\d(?:[\\s().-]*\\d){6,}(?!\\d)|[\\da-f]{8}(?:-[\\da-f]{4}){3}-[\\da-f]{12}"
            + "|(?<![\\p{L}\\d])\\d[\\d.,]*\\s*(?:triệu|nghìn|ngàn|vnd|đồng|₫|đ|tr|k|m2)(?![\\p{L}\\d])");
    private static final Pattern WHITESPACE = Pattern.compile("(?U)[\\s\\p{Cc}\\p{Cf}]+");

    private final RoomRepository repository;

    public RoomSearchSnapshotService(RoomRepository repository) {
        this.repository = repository;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public byte[] snapshot() {
        if (repository.countSearchRooms(null, null, null) > MAX_ROOMS) throw tooLarge();
        var buffer = new ByteArrayOutputStream();
        buffer.writeBytes(PREFIX);
        int count = 0;
        Pageable page = PageRequest.of(0, RoomSearchCatalog.SCAN_BATCH);
        do {
            var batch = repository.scanSearchRooms(null, null, null, page);
            for (var row : batch) {
                if (count == MAX_ROOMS) throw tooLarge();
                byte[] data = JSON.writeValueAsBytes(publicText(row));
                if ((long) buffer.size() + data.length + SUFFIX.length + (count == 0 ? 0 : 1) > MAX_BYTES) {
                    throw tooLarge();
                }
                if (count++ != 0) buffer.write(',');
                buffer.writeBytes(data);
            }
            page = batch.nextPageable();
        } while (page.isPaged());
        buffer.writeBytes(SUFFIX);
        return buffer.toByteArray();
    }

    private static RoomSearchRow publicText(RoomSearchRow row) {
        String code = clean(row.code(), 64);
        String title = clean(row.title(), 192);
        String property = clean(row.propertyName(), 192);
        if (code == null || title == null || property == null || row.roomId() == null) {
            throw new Unavailable("ROOM_SNAPSHOT_INVALID_PUBLIC_DATA");
        }
        return new RoomSearchRow(row.roomId(), code, title, clean(row.description(), 4096),
                property, clean(row.address(), 256));
    }

    static String clean(String value, int maxCodePoints) {
        if (value == null) return null;
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        String safe = normalized.lines().filter(line -> !PRIVATE_LINE.matcher(line).matches())
                .collect(java.util.stream.Collectors.joining(" "));
        safe = WHITESPACE.matcher(PRIVATE_VALUE.matcher(safe).replaceAll(" ")).replaceAll(" ").strip();
        if (safe.isEmpty()) return null;
        if (safe.codePointCount(0, safe.length()) <= maxCodePoints) return safe;
        return safe.substring(0, safe.offsetByCodePoints(0, maxCodePoints)).stripTrailing();
    }

    private static Unavailable tooLarge() { return new Unavailable("ROOM_SNAPSHOT_LIMIT_EXCEEDED"); }

    public static final class Unavailable extends RuntimeException {
        Unavailable(String code) { super(code); }
    }
}
