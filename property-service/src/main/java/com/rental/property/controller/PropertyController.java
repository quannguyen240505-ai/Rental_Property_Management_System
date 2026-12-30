package com.rental.property.controller;

import com.rental.property.auth.PropertyAccessService;
import com.rental.property.dto.request.CreatePropertyRequest;
import com.rental.property.dto.response.PropertyResponse;
import com.rental.property.service.PropertyService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/properties")
public class PropertyController {
    private final PropertyService propertyService;
    private final PropertyAccessService access;

    public PropertyController(PropertyService propertyService, PropertyAccessService access) {
        this.propertyService = propertyService;
        this.access = access;
    }

    @PostMapping
    public ResponseEntity<PropertyResponse> createProperty(
            @RequestBody CreatePropertyRequest request, HttpServletRequest httpRequest) {
        // STAFF cannot create an unassigned property and grant access to itself.
        access.requireOwner(httpRequest);
        return ResponseEntity.status(HttpStatus.CREATED).body(propertyService.createProperty(request));
    }

    @PutMapping("/{id}")
    public ResponseEntity<PropertyResponse> updateProperty(@PathVariable UUID id,
            @RequestBody CreatePropertyRequest request, HttpServletRequest httpRequest) {
        access.requireOwner(httpRequest);
        return ResponseEntity.ok(propertyService.updateProperty(id, request));
    }

    @GetMapping
    public ResponseEntity<List<PropertyResponse>> getAllProperties(HttpServletRequest httpRequest) {
        if (access.isOwner(httpRequest)) {
            return ResponseEntity.ok(propertyService.getAllProperties());
        }
        return ResponseEntity.ok(propertyService.getPropertiesByIds(
                access.getVisiblePropertyIds(httpRequest)).stream().map(this::withoutStaff).toList());
    }

    @GetMapping("/{id}")
    public ResponseEntity<PropertyResponse> getPropertyById(
            @PathVariable UUID id, HttpServletRequest httpRequest) {
        access.requirePropertyAccess(httpRequest, id);
        PropertyResponse item = propertyService.getPropertyById(id);
        return ResponseEntity.ok(access.isOwner(httpRequest) ? item : withoutStaff(item));
    }

    private PropertyResponse withoutStaff(PropertyResponse p) {
        if (p == null || p.assignedStaffIds() == null) return p;
        return new PropertyResponse(p.id(), p.name(), p.address(), p.description(), p.contactPhone(),
                p.createdAt(), p.updatedAt(), p.coverPhoto(), null, p.roomCount(), p.availableCount(), p.publicCount());
    }
}
