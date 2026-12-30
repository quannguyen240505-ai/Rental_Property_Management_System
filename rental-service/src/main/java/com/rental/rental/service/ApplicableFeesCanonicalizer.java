package com.rental.rental.service;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
public final class ApplicableFeesCanonicalizer {
    private static final Pattern CODE =
            Pattern.compile("[A-Z][A-Z0-9_]{0,63}");
    private static final int MAX_FEES = 100;
    private ApplicableFeesCanonicalizer() {
    }
    public static List<String> canonicalize(List<String> fees) {
        if (fees == null) {
            throw new IllegalArgumentException(
                    "Applicable fees must be explicitly provided");
        }
        if (fees.size() > MAX_FEES) {
            throw new IllegalArgumentException(
                    "Too many applicable fees");
        }
        Set<String> unique = new HashSet<>();
        for (String fee : fees) {
            if (fee == null || !CODE.matcher(fee).matches()) {
                throw new IllegalArgumentException(
                        "Invalid applicable fee charge code");
            }
            if (!unique.add(fee)) {
                throw new IllegalArgumentException(
                        "Duplicate applicable fee charge code");
            }
        }
        return unique.stream().sorted().toList();
    }
    public static String canonicalJson(List<String> fees) {
        return canonicalize(fees).stream()
                .map(code -> "\"" + code + "\"")
                .collect(Collectors.joining(",", "[", "]"));
    }
    public static String fingerprint(List<String> fees) {
        try {
            byte[] bytes = canonicalJson(fees)
                    .getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(bytes)
            );
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(
                    "SHA-256 unavailable", ex);
        }
    }
}
