
package com.rental.rental.controller;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.rental.rental.service.HistoricalTenantRecipientService;
import com.rental.rental.service.InternalTenantRecipientService;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@RestController
@RequestMapping("/internal/properties")
public class InternalTenantRecipientController {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");

    private final InternalTenantRecipientService service;
    private final Optional<HistoricalTenantRecipientService> history;

    public InternalTenantRecipientController(
            InternalTenantRecipientService service,
            Optional<HistoricalTenantRecipientService> history) {
        this.service = service;
        this.history = history;
    }

    @GetMapping("/{propertyId}/tenant-user-ids")
    public ResponseEntity<TenantRecipientResponse> getRecipients(
            @PathVariable UUID propertyId,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate asOf,
            @RequestParam(required = false) String occurredAt) {
        if (occurredAt != null) {
            Instant event;
            LocalDate eventDate;
            try {
                var timestamp = OffsetDateTime.parse(occurredAt);
                if (!ZoneOffset.UTC.equals(timestamp.getOffset())) {
                    throw new DateTimeException("Non-UTC event");
                }
                event = timestamp.toInstant();
                eventDate = event.atZone(VIETNAM).toLocalDate();
            } catch (DateTimeException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "occurredAt must be a UTC ISO instant");
            }
            if (asOf != null && !asOf.equals(eventDate)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                        "asOf must match the Vietnam date of occurredAt");
            }
            var recipients = history.orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                    "Complete historical occupancy cannot be verified")).findRecipients(propertyId, event);
            return ResponseEntity.ok(new TenantRecipientResponse(
                    propertyId, eventDate, recipients.tenantUserIds(), recipients.occurredAt()));
        }
        if (asOf == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "asOf or occurredAt is required");
        }
        List<UUID> userIds = service.findTenantUserIds(propertyId, asOf);

        return ResponseEntity.ok(
                new TenantRecipientResponse(
                        propertyId,
                        asOf,
                        userIds,
                        null
                )
        );
    }

    public record TenantRecipientResponse(
            UUID propertyId,
            LocalDate asOf,
            List<UUID> tenantUserIds,
            @JsonInclude(JsonInclude.Include.NON_NULL) @JsonFormat(shape = JsonFormat.Shape.STRING) Instant occurredAt
    ) {}
}
