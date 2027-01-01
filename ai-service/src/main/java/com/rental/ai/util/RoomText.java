package com.rental.ai.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.rental.ai.exception.RoomSnapshotFailure;
import tools.jackson.databind.JsonNode;

public record RoomText(String roomId, String title, String propertyName, String address, String code, String description) {
    static final int MAX_ROOMS = 5000;
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Pattern PRIVATE_LINE = Pattern.compile(
            "(?iu)^\\s*(?:[^\\p{L}\\d\\r\\n]+\\s*)?(?:name of tenant|tenant|khách thuê|người thuê|họ và tên|họ tên|chủ nhà|chủ trọ|hợp đồng|đặt cọc|giá thuê|diện tích|thanh toán|tài khoản|cccd|cmnd|liên hệ|điện thoại)\\s*[:=-].*$");
    private static final Pattern CONTACT = Pattern.compile(
            "(?iu)https?://[^\\s]+|www\\.[^\\s]+|[\\p{L}\\d._%+\\-]+@[\\p{L}\\d.\\-]+\\.[\\p{L}]{2,}|(?<!\\d)\\+?\\d(?:[\\s().-]*\\d){6,}(?!\\d)|[\\da-f]{8}(?:-[\\da-f]{4}){3}-[\\da-f]{12}|eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    private static final Pattern PRICE_OR_AREA = Pattern.compile(
            "(?iu)(?<![\\p{L}\\d])\\d[\\d.,]*\\s*(?:triệu|nghìn|ngàn|vnd|đồng|₫|đ|tr|k|m2)(?![\\p{L}\\d])");
    private static final Pattern NON_TEXT = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");

    public static List<RoomText> snapshot(JsonNode payload) {
        if (payload == null || !payload.isObject()) throw invalidSnapshot();
        var rooms = payload.path("rooms");
        if (!rooms.isArray() || rooms.size() > MAX_ROOMS) throw invalidSnapshot();
        var result = new ArrayList<RoomText>(rooms.size());
        var ids = new HashSet<String>();
        for (var row : rooms) {
            if (!row.isObject()) throw invalidSnapshot();
            String id = canonicalId(field(row, "roomId", false));
            if (id == null || !ids.add(id)) throw invalidSnapshot();
            String title = clean(field(row, "title", false), 192);
            String property = clean(field(row, "propertyName", false), 192);
            String code = clean(field(row, "code", false), 64);
            if (title.isEmpty() || property.isEmpty() || code.isEmpty()) throw invalidSnapshot();
            result.add(new RoomText(id, title, property, clean(field(row, "address", true), 256),
                    code, clean(field(row, "description", true), 4096)));
        }
        return List.copyOf(result);
    }

    public static String canonicalId(String value) {
        return value != null && UUID_TEXT.matcher(value).matches() ? UUID.fromString(value).toString() : null;
    }

    private static String field(JsonNode row, String key, boolean nullable) {
        var value = row.get(key);
        if (value == null || !value.isString() && !(nullable && value.isNull())) throw invalidSnapshot();
        return value.isNull() ? "" : value.asString();
    }

    private static String clean(String value, int limit) {
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC);
        String publicText = normalized.lines().filter(line -> !PRIVATE_LINE.matcher(line).matches())
                .collect(Collectors.joining(" "));
        String visible = NON_TEXT.matcher(publicText).replaceAll(" ");
        visible = CONTACT.matcher(visible).replaceAll(" ");
        visible = SPACE.matcher(PRICE_OR_AREA.matcher(visible).replaceAll(" ")).replaceAll(" ").strip();
        return visible.codePointCount(0, visible.length()) > limit
                ? visible.substring(0, visible.offsetByCodePoints(0, limit)).stripTrailing() : visible;
    }

    public String contentHash() {
        // Normalization removes embedded newlines, so the five fields have an unambiguous framing.
        String content = String.join("\n", "room-text-v1", title, propertyName, address, code, description);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is required", ex);
        }
    }

    private static RoomSnapshotFailure invalidSnapshot() {
        return new RoomSnapshotFailure("INVALID_PROPERTY_SNAPSHOT");
    }
}
