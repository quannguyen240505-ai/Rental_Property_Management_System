package com.rental.property.controller;

import com.rental.property.service.PropertyRoomLookupService;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Only the dedicated workload security chain may authorize this internal endpoint. */
@RestController
@RequestMapping("/internal/properties")
public class InternalPropertyRoomLookupController {
    private final PropertyRoomLookupService lookup;

    public InternalPropertyRoomLookupController(PropertyRoomLookupService lookup) {
        this.lookup = lookup;
    }

    @GetMapping("/{propertyId}/room-ids")
    public List<UUID> roomIds(@PathVariable("propertyId") UUID propertyId) {
        return lookup.findRoomIds(propertyId);
    }
}
