package com.rental.rental.controller;

import com.rental.rental.dto.CreateTenantProfileRequest;
import com.rental.rental.dto.TenantProfileResponse;
import com.rental.rental.service.TenantProfileService;

import jakarta.validation.Valid;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/tenant-profiles")
public class TenantProfileController {

    private final TenantProfileService service;

    public TenantProfileController(TenantProfileService service) {
        this.service = service;
    }

    @GetMapping
    public java.util.List<TenantProfileResponse> list() {
        return service.list();
    }

    @PostMapping
    public ResponseEntity<TenantProfileResponse> create(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String authorization,
            @Valid @RequestBody CreateTenantProfileRequest request) {

        var result = service.create(request, authorization);
        return ResponseEntity
                .status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(result.profile());
    }

    @GetMapping("/{id}")
    public ResponseEntity<TenantProfileResponse> getById(
            @PathVariable UUID id) {

        return ResponseEntity.ok(service.getById(id));
    }
}
