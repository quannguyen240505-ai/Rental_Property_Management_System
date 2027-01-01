package com.rental.property.dto.request;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.UUID;
import java.util.regex.Pattern;

public record RoomSearchRequest(String query, UUID propertyId, Long maxRent, BigDecimal minArea,
                                Order sort, int page, int size) {
    private static final Pattern UUID_FORMAT = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Pattern DECIMAL = Pattern.compile("[0-9]{1,19}(?:\\.[0-9]{1,12})?");

    public enum Order { RELEVANCE, PRICE_ASC, PRICE_DESC }

    public static RoomSearchRequest parse(String query, String property, String rent, String area,
                                          String order, String page, String size) {
        String trimmed = query == null ? "" : query.replaceAll("(?U)^\\s+|\\s+$", "");
        if (trimmed.codePointCount(0, trimmed.length()) > 200) throw new InvalidInput("q");
        if (property != null && !UUID_FORMAT.matcher(property).matches()) throw new InvalidInput("propertyId");

        BigDecimal rentLimit = decimal(rent, "maxRent");
        Long maxRent = null;
        if (rentLimit != null) {
            try {
                maxRent = rentLimit.setScale(0, RoundingMode.FLOOR).longValueExact();
            } catch (ArithmeticException ex) {
                throw new InvalidInput("maxRent");
            }
        }
        Order sort;
        try {
            sort = order == null ? Order.RELEVANCE : Order.valueOf(order);
        } catch (IllegalArgumentException ex) {
            throw new InvalidInput("sort");
        }
        return new RoomSearchRequest(trimmed, property == null ? null : UUID.fromString(property), maxRent,
                decimal(area, "minArea"), sort, integer(page, 0, 0, Integer.MAX_VALUE, "page"),
                integer(size, 12, 1, 50, "size"));
    }

    public long offset() {
        return (long) page * size;
    }

    private static BigDecimal decimal(String value, String name) {
        if (value == null) return null;
        if (!DECIMAL.matcher(value).matches()) throw new InvalidInput(name);
        return new BigDecimal(value);
    }

    private static int integer(String value, int defaultValue, int min, int max, String name) {
        if (value == null) return defaultValue;
        if (!value.matches("[0-9]{1,10}")) throw new InvalidInput(name);
        long parsed = Long.parseLong(value);
        if (parsed < min || parsed > max) throw new InvalidInput(name);
        return (int) parsed;
    }

    public static final class InvalidInput extends RuntimeException {
        public InvalidInput(String parameter) { super(parameter); }
    }
}
