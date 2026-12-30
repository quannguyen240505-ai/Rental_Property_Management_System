package com.rental.property.controller;

import com.rental.property.dto.PricingContract;
import com.rental.property.service.PricingPolicyService;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/properties/{propertyId}/pricing")
public class InternalPricingController {
    private final PricingPolicyService pricing;

    public InternalPricingController(PricingPolicyService pricing) {
        this.pricing = pricing;
    }

    @GetMapping
    public PricingContract.Response read(@PathVariable UUID propertyId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return pricing.read(propertyId, from, to);
    }
}
