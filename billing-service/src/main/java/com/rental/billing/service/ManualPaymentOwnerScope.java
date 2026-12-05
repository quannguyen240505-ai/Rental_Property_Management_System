package com.rental.billing.service;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
@EnableConfigurationProperties(ManualPaymentOwnerScope.Assignments.class)
public class ManualPaymentOwnerScope {
    @ConfigurationProperties("billing.manual-payment")
    public record Assignments(Map<UUID, Set<UUID>> ownerProperties) {
        public Assignments {
            ownerProperties = ownerProperties == null ? Map.of() : Map.copyOf(ownerProperties);
        }
    }

    private final Assignments assignments;

    public ManualPaymentOwnerScope(Assignments assignments) {
        this.assignments = assignments;
    }

    public void require(String owner, String property) {
        if (!assignments.ownerProperties().getOrDefault(UUID.fromString(owner), Set.of())
                .contains(UUID.fromString(property))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "MANUAL_PAYMENT_PROPERTY_FORBIDDEN");
        }
    }
}
