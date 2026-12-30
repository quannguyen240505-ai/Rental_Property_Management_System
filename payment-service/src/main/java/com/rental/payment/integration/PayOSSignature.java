package com.rental.payment.integration;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class PayOSSignature {
    private final JsonMapper json;
    private final SecretKeySpec key;

    PayOSSignature(JsonMapper json, String checksumKey) {
        this.json = json;
        this.key = new SecretKeySpec(checksumKey.getBytes(UTF_8), "HmacSHA256");
    }

    JsonNode verifiedData(JsonNode envelope) {
        String digest = PayOSPaymentProvider.requiredText(envelope, "signature");
        var data = envelope.get("data");
        if (!digest.matches("[a-fA-F0-9]{64}") || data == null || !data.isObject()) {
            throw new IllegalArgumentException();
        }
        var fields = new TreeMap<String, String>();
        data.properties().forEach(field -> {
            if (!field.getKey().matches("[A-Za-z][A-Za-z0-9]*")) throw new IllegalArgumentException();
            String value = canonicalValue(field.getValue());
            // Unescaped delimiters could make two different data objects share the same signature input.
            if (value.matches("(?s).*&[A-Za-z][A-Za-z0-9]*=.*")) throw new IllegalArgumentException();
            fields.put(field.getKey(), value);
        });
        String canonical = fields.entrySet().stream()
                .map(field -> field.getKey() + "=" + field.getValue()).collect(Collectors.joining("&"));
        if (!MessageDigest.isEqual(hmac(canonical), HexFormat.of().parseHex(digest))) {
            throw new IllegalArgumentException();
        }
        return data;
    }

    private String canonicalValue(JsonNode value) {
        if (value.isArray()) {
            var array = json.createArrayNode();
            for (var item : value) {
                if (!item.isObject()) throw new IllegalArgumentException();
                var fields = new TreeMap<String, JsonNode>();
                item.properties().forEach(field -> fields.put(field.getKey(), field.getValue()));
                var sorted = json.createObjectNode();
                fields.forEach(sorted::set);
                array.add(sorted);
            }
            return json.writeValueAsString(array);
        }
        if (value.isObject()) throw new IllegalArgumentException();
        if (value.isNull() || "null".equals(value.asString()) || "undefined".equals(value.asString())) return "";
        return value.asString();
    }

    String sign(String canonical) {
        return HexFormat.of().formatHex(hmac(canonical));
    }

    private byte[] hmac(String canonical) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(canonical.getBytes(UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", ex);
        }
    }
}
