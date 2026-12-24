package com.rental.property.controller;

import com.rental.property.service.PropertyOccupancyHistoryService;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Workload-only; no Gateway route or public authorization. */
@RestController
@RequestMapping("/internal/properties/{propertyId}/occupancy-history")
public class InternalPropertyOccupancyHistoryController {
    private final PropertyOccupancyHistoryService history;
    public InternalPropertyOccupancyHistoryController(PropertyOccupancyHistoryService history) {
        this.history = history;
    }

    @GetMapping
    public PropertyOccupancyHistoryService.Response read(
            @PathVariable("propertyId") String rawPropertyId,
            @RequestParam String occurredAt) {
        UUID propertyId;
        try {
            propertyId = UUID.fromString(rawPropertyId);
            if (!propertyId.toString().equalsIgnoreCase(rawPropertyId)) {
                throw new IllegalArgumentException("Non-canonical UUID");
            }
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_PROPERTY_ID");
        }

        if (!occurredAt.endsWith("Z"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_OCCURRED_AT_UTC");
        try { return history.read(propertyId, Instant.parse(occurredAt)); }
        catch (java.time.DateTimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_OCCURRED_AT_UTC");
        }
    }
}
