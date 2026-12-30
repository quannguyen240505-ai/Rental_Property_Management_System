package com.rental.auth.controller;

import com.rental.auth.dto.request.IntrospectionRequest;
import com.rental.auth.dto.response.IntrospectionResponse;
import com.rental.auth.service.OwnerLookupService;
import com.rental.auth.service.TokenIntrospectionService;

import jakarta.validation.Valid;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/auth")
public class InternalAuthController {

    private final TokenIntrospectionService introspectionService;
    private final OwnerLookupService ownerLookupService;

    public InternalAuthController(TokenIntrospectionService introspectionService, OwnerLookupService ownerLookupService) {
        this.introspectionService = introspectionService;
        this.ownerLookupService = ownerLookupService;
    }

    @PostMapping("/introspect")
    public IntrospectionResponse introspect(
            @Valid @RequestBody IntrospectionRequest request) {

        return introspectionService.introspect(request.token());
    }

    @GetMapping("/owner")
    public OwnerLookupResponse owner() {
        return new OwnerLookupResponse(ownerLookupService.activeOwnerId());
    }

    public record OwnerLookupResponse(UUID ownerUserId) {
    }
}
