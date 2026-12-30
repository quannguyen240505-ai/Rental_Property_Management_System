package com.rental.property.controller;

import com.rental.property.auth.PropertyAccessService;
import com.rental.property.dto.PricingContract;
import com.rental.property.service.PricingPolicyService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;
import java.time.LocalDate;
import java.util.UUID;

@RestController
@RequestMapping("/api/properties/{propertyId}/pricing")
public class PricingPolicyController {
    private final PricingPolicyService pricing;
    private final PropertyAccessService access;
    public PricingPolicyController(PricingPolicyService pricing, PropertyAccessService access) {
        this.pricing = pricing;
        this.access = access;
    }

    @GetMapping
    public PricingContract.Response read(@PathVariable UUID propertyId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            HttpServletRequest request) {
        access.requirePropertyAccess(request, propertyId);
        return pricing.read(propertyId, from, to);
    }

    @PutMapping
    public PricingContract.Policy publish(@PathVariable UUID propertyId,
            @RequestBody PricingContract.Update body, HttpServletRequest request) {
        access.requireOwner(request);
        return pricing.publish(propertyId, access.verifiedUserId(request), body);
    }
}
