package com.rental.property.service;

import com.rental.property.dto.request.CreatePropertyRequest;
import com.rental.property.dto.response.PropertyResponse;
import com.rental.property.entity.Property;
import com.rental.property.repository.PropertyRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@Service
public class PropertyService {
    private final PropertyRepository propertyRepository;
    private final PropertyGalleryService gallery;

    public PropertyService(PropertyRepository propertyRepository) { this(propertyRepository, null); }
    @org.springframework.beans.factory.annotation.Autowired
    public PropertyService(PropertyRepository propertyRepository, PropertyGalleryService gallery) {
        this.propertyRepository = propertyRepository;
        this.gallery = gallery;
    }

    @Transactional
    public PropertyResponse createProperty(CreatePropertyRequest request) {
        Property property = new Property();
        applyInformation(property, request);
        Property saved = propertyRepository.saveAndFlush(property);
        if (request.photos() != null) gallery.replaceProperty(saved.getId(), request.photos());
        return toResponse(saved, true);
    }

    @Transactional
    public PropertyResponse updateProperty(UUID id, CreatePropertyRequest request) {
        Property property = propertyRepository.findByIdForUpdate(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Property not found"));
        applyInformation(property, request);
        Property saved = propertyRepository.saveAndFlush(property);
        if (request.photos() != null) gallery.replaceProperty(id, request.photos());
        return toResponse(saved, true);
    }

    private void applyInformation(Property property, CreatePropertyRequest request) {
        if (request == null
                || request.name() == null
                || request.name().isBlank()
                || request.name().trim().length() > 150
                || request.address() == null
                || request.address().isBlank()
                || request.address().trim().length() > 255
                || (request.contactPhone() != null
                && request.contactPhone().trim().length() > 20)) {

            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Invalid property information"
            );
        }
        property.setName(request.name().trim());
        property.setAddress(request.address().trim());
        property.setDescription(request.description());
        property.setContactPhone(
                request.contactPhone() == null
                        ? null
                        : request.contactPhone().trim()
        );
    }

    private PropertyResponse toResponse(Property property) { return toResponse(property, false); }
    private PropertyResponse toResponse(Property property, boolean full) {
        if (gallery == null) return new PropertyResponse(property.getId(), property.getName(),
                property.getAddress(), property.getDescription(), property.getContactPhone(),
                property.getCreatedAt(), property.getUpdatedAt());
        var extra = gallery.propertySummary(property.getId(), full);
        return new PropertyResponse(property.getId(), property.getName(),
                property.getAddress(), property.getDescription(), property.getContactPhone(),
                property.getCreatedAt(), property.getUpdatedAt(), extra.cover(), extra.staffIds(),
                extra.total(), extra.available(), extra.published());
    }

    @Transactional(readOnly = true)
    public List<PropertyResponse> getAllProperties() {
        return propertyRepository.findAll().stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public List<PropertyResponse> getPropertiesByIds(List<UUID> ids) {
        return propertyRepository.findAllById(ids).stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public PropertyResponse getPropertyById(UUID id) {
        Property property = propertyRepository.findById(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Property not found"));
        return toResponse(property, true);
    }
}
