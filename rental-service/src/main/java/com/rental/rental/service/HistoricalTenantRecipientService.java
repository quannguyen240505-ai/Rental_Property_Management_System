package com.rental.rental.service;

import com.rental.rental.property.PropertyOccupancyHistoryClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = {"app.workload.enabled", "app.property.occupancy-history.contract-confirmed"},
        havingValue = "true")
public class HistoricalTenantRecipientService {
    private final PropertyOccupancyHistoryClient propertyHistory;
    private final HistoricalRecipientEvidence evidence;

    public HistoricalTenantRecipientService(PropertyOccupancyHistoryClient propertyHistory,
            HistoricalRecipientEvidence evidence) {
        this.propertyHistory = propertyHistory;
        this.evidence = evidence;
    }

    public HistoricalRecipients findRecipients(UUID propertyId, Instant occurredAt) {
        if (occurredAt.isAfter(Instant.now())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Historical occupancy cannot be verified for a future event");
        }
        var history = propertyHistory.getHistory(propertyId, occurredAt);
        try {
            return new HistoricalRecipients(history.occurredAt(), evidence.resolve(history));
        } catch (DataAccessException | TransactionException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Rental occupancy evidence unavailable");
        }
    }

    public record HistoricalRecipients(Instant occurredAt, List<UUID> tenantUserIds) {}
}
