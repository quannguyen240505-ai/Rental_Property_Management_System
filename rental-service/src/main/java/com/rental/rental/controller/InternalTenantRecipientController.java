
package com.rental.rental.controller;

import com.rental.rental.service.InternalTenantRecipientService;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/internal/properties")
public class InternalTenantRecipientController {

    private final InternalTenantRecipientService service;

    public InternalTenantRecipientController(
            InternalTenantRecipientService service) {
        this.service = service;
    }

    @GetMapping("/{propertyId}/tenant-user-ids")
    public ResponseEntity<TenantRecipientResponse> getRecipients(
            @PathVariable UUID propertyId,
            @RequestParam
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate asOf) {

        List<UUID> userIds =
                service.findTenantUserIds(propertyId, asOf);

        return ResponseEntity.ok(
                new TenantRecipientResponse(
                        propertyId,
                        asOf,
                        userIds
                )
        );
    }

    public record TenantRecipientResponse(
            UUID propertyId,
            LocalDate asOf,
            List<UUID> tenantUserIds
    ) {}
}
