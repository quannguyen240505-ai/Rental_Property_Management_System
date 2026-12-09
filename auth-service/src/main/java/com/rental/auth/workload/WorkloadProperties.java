package com.rental.auth.workload;

import java.util.Map;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("app.workload")
record WorkloadProperties(
        String issuer,
        @DefaultValue("300") int ttlSeconds,
        @DefaultValue Signing signing,
        Map<String, Client> clients) {

    record Signing(String activeKid, String privateKeyPath, String publicKeyPath,
                   String rotationPublicKeys) {
    }

    record Client(boolean enabled, String secretHash, String audience, Set<String> scopes) {
        @Override
        public String toString() {
            return "Client[enabled=" + enabled + ", audience=" + audience + ", scopes=" + scopes + "]";
        }
    }
}
