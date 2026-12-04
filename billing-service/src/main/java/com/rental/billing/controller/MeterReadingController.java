package com.rental.billing.controller;

import java.util.List;
import java.net.URI;

import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.rental.billing.dto.MeterReadingResponse;
import com.rental.billing.service.MeterReadingService;
import com.rental.billing.service.MeterEvidenceService;
import org.springframework.http.MediaType;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;

import com.rental.billing.dto.MeterReadingRequest;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/meter-readings")
public class MeterReadingController {

    private final MeterReadingService service;

    public MeterReadingController(MeterReadingService service) {
        this.service = service;
    }

    @GetMapping
    public List<MeterReadingResponse> findByRoomAndPeriod(
            @RequestParam("roomId") String roomId,
            @RequestParam("period") String period,
            Authentication authentication) {

        return service.findByRoomAndPeriod(
                roomId,
                period,
                authentication);
    }
    @PostMapping(consumes = {MediaType.APPLICATION_JSON_VALUE, "application/*+json"})
    @ResponseStatus(HttpStatus.CREATED)
    public MeterReadingResponse create(
            @Valid @RequestBody MeterReadingRequest request,
            Authentication authentication) {

        if (request.evidenceUrl() != null && !request.evidenceUrl().isBlank()) {
            try {
                URI link = URI.create(request.evidenceUrl().strip());
                if (link.getHost() == null || link.getUserInfo() != null
                        || link.normalize().getPath().toLowerCase(java.util.Locale.ROOT)
                                .startsWith(MeterEvidenceService.PREFIX)
                        || !("https".equalsIgnoreCase(link.getScheme()) || "http".equalsIgnoreCase(link.getScheme()))) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_LEGACY_EVIDENCE_URL");
            }
        }
        return service.create(request, authentication);
    }
}
