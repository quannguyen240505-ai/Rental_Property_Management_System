package com.rental.property.service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.rental.property.dto.request.RoomSearchRequest;
import com.rental.property.repository.RoomRepository.SearchLocation;

final class RoomQueryParser {
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final Pattern SPACE = Pattern.compile("(?U)\\s+");
    private static final Pattern PRICE = Pattern.compile(
            "\\b(duoi|khong qua|toi da|khong vuot(?: qua)?|tran(?: gia)?)\\s+"
                    + "(?:(?:gia|tien phong)\\s+)?(\\d{1,3}(?:\\.\\d{3})+|\\d{1,19}(?:[.,]\\d{1,3})?)\\s*"
                    + "(trieu|tr|cu|vnd|dong|d|₫)(\\d{1,3}|\\s+ruoi)?(?![a-z0-9])");
    private static final Pattern AREA = Pattern.compile(
            "\\b(tu|it nhat|tren)\\s+(\\d{1,8}(?:[.,]\\d{1,4})?)\\s*(?:m2|met vuong)\\b");
    private static final Pattern LOCATION_HINT = Pattern.compile(
            "\\b(?:o|tai|trong|thuoc|khu|duong|phuong|quan|huyen|thanh pho|tinh)\\b");
    private static final Pattern PLACE_PREFIX = Pattern.compile("\\b(?:o|tai|trong|thuoc|khu|duong)\\s*$");
    private static final Pattern SOFT_PREFIX = Pattern.compile(
            "\\b(?:gan|cach|quanh|doi dien|khong(?: can| bat buoc| yeu cau)?|uu tien|thich|khoang)(?:\\s+(?:o|tai|trong|khu))?\\s*$");
    private static final Pattern NUMERIC_PREFERENCE = Pattern.compile(
            "\\b(?:uu tien|thich|mong(?: muon)?|neu(?: co)?|khoang)"
                    + "(?:\\s+(?:phong|rong|co|gia|tien|thue|dien|tich|muc|ngan|sach))*\\s*$");
    private static final Pattern RENTAL = Pattern.compile("\\b(?:phong|tro|thue|studio|can ho)\\b");
    private static final Pattern HOW_TO = Pattern.compile(
            "^(?:cach|huong dan|lam sao|chi cach) (?:de )?(?:lam|xin|nop|cap|doi|sua|tai|cai|khoi phuc)\\b");
    private static final Pattern ADMIN = Pattern.compile("\\b(?:thu tuc|cap|xin|lam|gia han|nop ho so)\\b");
    private static final Pattern ADMIN_OBJECT = Pattern.compile("\\b(?:ho chieu|can cuoc|cccd|thi thuc|visa)\\b");
    private static final Set<String> GLUE = Set.of("tim", "kiem", "cho", "minh", "toi", "muon", "can", "xem", "phong",
            "tro", "thue", "o", "tai", "trong", "thuoc", "voi", "va", "co", "gia", "tien", "dien",
            "tich", "mong", "duoc", "khong", "vay", "a", "len", "xuong", "thang");

    record Plan(RoomSearchRequest request, Set<UUID> propertyIds, Long maxRent, BigDecimal minArea,
                RoomAmenities.Requirements amenities, boolean amenityOnly, boolean browse, boolean blocked) {}

    private record LocationHit(int start, int end, Set<UUID> ids) {}

    private RoomQueryParser() {}

    static Plan parse(RoomSearchRequest request, Supplier<List<SearchLocation>> locations) {
        String query = request.query();
        String words = RoomKeywordRanking.normalize(query);
        Set<UUID> properties = request.propertyId() == null ? Set.of() : Set.of(request.propertyId());
        var none = new RoomAmenities.Requirements(Map.of(), false);
        if (query.isEmpty()) return new Plan(request, properties, request.maxRent(), request.minArea(), none, false, true, false);
        if (words.isEmpty() || noise(words) || outsideDomain(words)) {
            return new Plan(request, properties, request.maxRent(), request.minArea(), none, false, false, true);
        }
        if (word(words, "hoac")) {
            return new Plan(request, properties, request.maxRent(), request.minArea(), none, false, false, false);
        }

        String text = fold(query);
        var residue = new StringBuilder(text);
        Long maxRent = request.maxRent();
        BigDecimal minArea = request.minArea();
        boolean structured = false;
        var price = PRICE.matcher(text);
        while (price.find()) {
            if (softNumber(text, price.start())) continue;
            Long value = rentLimit(price.group(2), price.group(3), price.group(4), "duoi".equals(price.group(1)));
            if (value == null) continue;
            maxRent = maxRent == null ? value : Math.min(maxRent, value);
            mask(residue, price.start(), price.end());
            structured = true;
        }
        var area = AREA.matcher(text);
        while (area.find()) {
            if (softNumber(text, area.start())) continue;
            var amount = new BigDecimal(area.group(2).replace(',', '.'));
            boolean strict = "tren".equals(area.group(1));
            var limit = strict ? amount.setScale(2, RoundingMode.FLOOR).add(new BigDecimal("0.01"))
                    : amount.setScale(2, RoundingMode.CEILING);
            if (minArea == null || limit.compareTo(minArea) > 0) minArea = limit;
            mask(residue, area.start(), area.end());
            structured = true;
        }

        String remainder = RoomKeywordRanking.normalize(residue.toString());
        if (shouldLookUp(remainder)) {
            var withoutLocation = new StringBuilder(remainder);
            for (var hit : locations(remainder, locations.get())) {
                var intersection = new HashSet<>(hit.ids());
                if (!properties.isEmpty()) intersection.retainAll(properties);
                if (intersection.isEmpty()) {
                    return new Plan(request, Set.of(), maxRent, minArea, none, false, false, true);
                }
                properties = Set.copyOf(intersection);
                mask(withoutLocation, hit.start(), hit.end());
                structured = true;
            }
            remainder = withoutLocation.toString().strip();
        }

        var requirements = RoomAmenities.requirements(query);
        boolean browse = structured && requirements.values().isEmpty() && onlyGlue(remainder);
        boolean amenityOnly = !requirements.values().isEmpty() && onlyGlue(RoomAmenities.withoutKnownPhrases(remainder));
        return new Plan(request, properties, maxRent, minArea, requirements, amenityOnly, browse,
                requirements.conflict() || maxRent != null && maxRent < 0);
    }

    static String fold(String text) {
        String decomposed = Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFKD);
        return SPACE.matcher(MARKS.matcher(decomposed).replaceAll("").replace('đ', 'd')).replaceAll(" ");
    }

    private static boolean onlyGlue(String text) {
        return text.isBlank() || java.util.Arrays.stream(text.split(" +")).allMatch(GLUE::contains);
    }

    private static boolean outsideDomain(String words) {
        return !RENTAL.matcher(words).find() && (HOW_TO.matcher(words).find()
                || ADMIN.matcher(words).find() && ADMIN_OBJECT.matcher(words).find());
    }

    private static boolean word(String text, String word) {
        return (" " + text + " ").contains(" " + word + " ");
    }

    private static boolean noise(String words) {
        return java.util.Arrays.stream(words.split(" ")).allMatch(token ->
                token.matches("([a-z])\\1{3,}")
                        || token.length() >= 4 && token.matches("[a-z]+")
                        && ("qwertyuiop".contains(token) || "asdfghjkl".contains(token) || "zxcvbnm".contains(token)
                        || !token.matches(".*[aeiouy].*")));
    }

    private static boolean soft(String text, int start) {
        return SOFT_PREFIX.matcher(text.substring(Math.max(0, start - 40), start)).find();
    }

    private static boolean softNumber(String text, int start) {
        return soft(text, start) || NUMERIC_PREFERENCE.matcher(text.substring(Math.max(0, start - 48), start)).find();
    }

    private static Long rentLimit(String literal, String unit, String tail, boolean strict) {
        var number = new BigDecimal(literal.matches("\\d{1,3}(?:\\.\\d{3})+") ? literal.replace(".", "") : literal.replace(',', '.'));
        if ("trieu".equals(unit) || "tr".equals(unit) || "cu".equals(unit)) {
            if (tail != null) {
                var fraction = tail.isBlank() ? BigDecimal.ZERO
                        : tail.strip().equals("ruoi") ? new BigDecimal("0.5") : new BigDecimal("0." + tail);
                if (number.scale() > 0) return null;
                number = number.add(fraction);
            }
            number = number.movePointRight(6);
        } else if (tail != null) {
            return null;
        }
        var rounded = number.setScale(0, strict ? RoundingMode.CEILING : RoundingMode.FLOOR);
        if (strict) rounded = rounded.subtract(BigDecimal.ONE);
        try {
            return rounded.longValueExact();
        } catch (ArithmeticException ex) {
            return null;
        }
    }

    private static boolean shouldLookUp(String text) {
        return LOCATION_HINT.matcher(text).find()
                || (text.contains(" ") && text.split(" ").length <= 4 && !RENTAL.matcher(text).find());
    }

    private static List<LocationHit> locations(String text, List<SearchLocation> rows) {
        var aliases = new HashMap<String, Set<UUID>>();
        for (var room : rows) {
            addAlias(aliases, room.getName(), room.getId());
            String name = RoomKeywordRanking.normalize(room.getName());
            addAlias(aliases, name.replaceFirst("^(?:khu tro|nha tro|khu) ", ""), room.getId());
            if (room.getAddress() == null) continue;
            for (String part : room.getAddress().split("[,;]")) {
                String place = RoomKeywordRanking.normalize(part).replaceFirst("^\\d+[a-z]? ", "");
                addAlias(aliases, place, room.getId());
                addAlias(aliases, place.replaceFirst("^(?:thanh pho|tinh|duong|phuong|quan|huyen|thi xa) ", ""), room.getId());
            }
        }
        var matches = new ArrayList<LocationHit>();
        String padded = " " + text + " ";
        for (var entry : aliases.entrySet()) {
            String alias = entry.getKey();
            String search = " " + alias + " ";
            for (int index = padded.indexOf(search); index >= 0; index = padded.indexOf(search, index + 1)) {
                String prefix = text.substring(0, index);
                boolean explicit = alias.matches("^(?:khu|duong|thanh pho|tinh|phuong|quan|huyen) .+");
                if (!soft(text, index) && (explicit || alias.equals(text) || PLACE_PREFIX.matcher(prefix).find())) {
                    matches.add(new LocationHit(index, index + alias.length(), entry.getValue()));
                }
            }
        }
        matches.sort(Comparator.<LocationHit>comparingInt(hit -> hit.end() - hit.start()).reversed()
                .thenComparingInt(LocationHit::start));
        var result = new ArrayList<LocationHit>();
        for (var match : matches) {
            if (result.stream().noneMatch(hit -> hit.start() < match.end() && match.start() < hit.end())) {
                result.add(match);
            }
        }
        return result;
    }

    private static void addAlias(Map<String, Set<UUID>> aliases, String value, UUID id) {
        String alias = RoomKeywordRanking.normalize(value);
        if (alias.contains(" ")) aliases.computeIfAbsent(alias, ignored -> new HashSet<>()).add(id);
    }

    private static void mask(StringBuilder buffer, int start, int end) {
        buffer.replace(start, end, " ".repeat(end - start));
    }
}
