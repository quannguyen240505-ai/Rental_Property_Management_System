package com.rental.auth.service;

import com.rental.auth.exception.ApiException;
import com.rental.auth.workload.TenantVerifierWorkloadCredential;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "app.role-management.verifier.enabled", havingValue = "true")
class RentalTenantRoleVerifier implements TenantRoleVerifier {
    private static final Set<String> DENIALS = Set.of("CONTRACT_NOT_FOUND", "CONTRACT_NOT_ACTIVE",
            "TENANT_IDENTITY_MISMATCH", "ACTIVATION_NOT_CONFIRMED");
    private static final int MAX_BODY = 8192;
    private final RestClient http;
    private final URI endpoint;
    private final TenantVerifierWorkloadCredential credential;
    private final JsonMapper json = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    RentalTenantRoleVerifier(TenantVerifierWorkloadCredential credential,
            @Value("${app.role-management.verifier.base-url:}") String baseUrl) {
        this.credential = credential;
        this.endpoint = endpoint(baseUrl);
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(2));
        factory.setReadTimeout(Duration.ofSeconds(3));
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    private static URI endpoint(String value) {
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            boolean loopback = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host);
            if (host != null && uri.getUserInfo() == null && uri.getQuery() == null
                    && uri.getFragment() == null && (uri.getPath().isEmpty() || "/".equals(uri.getPath()))
                    && ("https".equalsIgnoreCase(uri.getScheme())
                        || (loopback && "http".equalsIgnoreCase(uri.getScheme())))) {
                return uri.resolve("/internal/tenant-role/verify");
            }
        } catch (RuntimeException ignored) {
            // Do not expose configuration in startup errors.
        }
        throw new IllegalStateException("Verifier base URL must be HTTPS or loopback HTTP");
    }

    @Override
    public Evidence verify(UUID target, UUID contract) {
        try {
            String token = credential.issue();
            Instant started = Instant.now();
            return http.post().uri(endpoint)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .headers(h -> h.setBearerAuth(token))
                    .body(Map.of("targetUserId", target, "contractId", contract))
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status == 409) throw conflict("RENTAL_EVIDENCE_CONFLICT");
                        if (status != 200) throw unavailable();
                        MediaType type = response.getHeaders().getContentType();
                        if (type == null || !MediaType.APPLICATION_JSON.isCompatibleWith(type)) throw unavailable();
                        byte[] body = response.getBody().readNBytes(MAX_BODY + 1);
                        if (body.length == 0 || body.length > MAX_BODY
                                || Duration.between(started, Instant.now()).compareTo(Duration.ofSeconds(6)) > 0) {
                            throw unavailable();
                        }
                        return decode(json.readTree(body), target, contract, started);
                    });
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            // Never include remote response bodies, bearer tokens or client secrets in errors.
            throw unavailable();
        }
    }

    static Evidence decode(JsonNode node, UUID target, UUID contract, Instant started) {
        if (node == null || !node.isObject() || !node.path("eligible").isBoolean()) throw unavailable();
        String reason = text(node, "reasonCode");
        if (!node.path("eligible").booleanValue()) {
            if (!DENIALS.contains(reason)) throw unavailable();
            throw conflict("RENTAL_NOT_ELIGIBLE");
        }
        if (!"ELIGIBLE".equals(reason) || !target.equals(uuid(node, "targetUserId"))
                || !contract.equals(uuid(node, "contractId"))) throw unavailable();
        JsonNode version = node.path("contractVersion");
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.longValue() < 0) throw unavailable();
        Instant verified;
        try {
            verified = Instant.parse(text(node, "verifiedAt"));
        } catch (RuntimeException ex) {
            throw unavailable();
        }
        if (verified.isBefore(started.minusSeconds(2)) || !fresh(verified, Instant.now())) throw unavailable();
        return new Evidence(target, contract, uuid(node, "tenantProfileId"), version.longValue(),
                uuid(node, "activationOperationId"), uuid(node, "occupancyId"), verified);
    }

    static boolean fresh(Instant verified, Instant now) {
        return verified != null && !verified.isBefore(now.minusSeconds(10))
                && !verified.isAfter(now.plusSeconds(2));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.asString().isBlank()) throw unavailable();
        return value.asString();
    }

    private static UUID uuid(JsonNode node, String field) {
        try {
            String raw = text(node, field);
            UUID id = UUID.fromString(raw);
            if (!id.toString().equalsIgnoreCase(raw) || id.equals(new UUID(0, 0))) throw unavailable();
            return id;
        } catch (RuntimeException ex) {
            throw unavailable();
        }
    }

    private static ApiException conflict(String code) {
        return new ApiException(HttpStatus.CONFLICT, code, "Rental contract eligibility not confirmed");
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "RENTAL_VERIFIER_UNAVAILABLE",
                "Rental verification unavailable or invalid");
    }
}
