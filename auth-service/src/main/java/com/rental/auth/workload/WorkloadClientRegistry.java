package com.rental.auth.workload;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;

final class WorkloadClientRegistry {
    private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Pattern SCOPE = Pattern.compile("[a-z][a-z0-9._:-]{0,127}");
    private static final Pattern BCRYPT_HASH = Pattern.compile("\\$2[aby]\\$12\\$[./A-Za-z0-9]{53}");

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
    private final String dummyHash = encoder.encode(UUID.randomUUID().toString());
    private final Map<String, WorkloadProperties.Client> clients;

    WorkloadClientRegistry(Map<String, WorkloadProperties.Client> clients) {
        this.clients = clients == null ? Map.of() : Map.copyOf(clients);
        this.clients.forEach(WorkloadClientRegistry::validate);
    }

    Grant authorize(String clientId, String secret, String audience, String scope) {
        if (!CLIENT_ID.matcher(clientId).matches() || secret.isBlank()
                || secret.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
        }

        var client = clients.get(clientId);
        boolean enabled = client != null && client.enabled();
        boolean matches = encoder.matches(secret, enabled ? client.secretHash() : dummyHash);
        if (!matches || !enabled) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
        }
        if (audience != null && !client.audience().equals(audience)) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_REQUEST);
        }
        if (scope == null) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_SCOPE);
        }
        var requested = new LinkedHashSet<>(Arrays.asList(scope.split(" ", -1)));
        if (requested.stream().anyMatch(value -> !SCOPE.matcher(value).matches())
                || !client.scopes().containsAll(requested)) {
            throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_SCOPE);
        }
        return new Grant(clientId, client.audience(), String.join(" ", requested));
    }

    private static void validate(String id, WorkloadProperties.Client client) {
        if (!CLIENT_ID.matcher(id).matches() || client.audience() == null || client.audience().isBlank()
                || client.scopes() == null || client.scopes().isEmpty()
                || client.scopes().stream().anyMatch(value -> !SCOPE.matcher(value).matches())) {
            throw new IllegalStateException("Invalid workload client registration");
        }
        String hash = client.secretHash();
        if ((client.enabled() || (hash != null && !hash.isBlank()))
                && (hash == null || !BCRYPT_HASH.matcher(hash).matches())) {
            throw new IllegalStateException("Workload client secret hash must use BCrypt with cost 12");
        }
    }

    record Grant(String clientId, String audience, String scope) {
    }
}
