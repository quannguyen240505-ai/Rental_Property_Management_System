package com.rental.billing.controller;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.service.InvoiceService;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/invoices")
public class InvoiceController {

    private final InvoiceService service;

    public InvoiceController(InvoiceService service) {
        this.service = service;
    }

    @GetMapping
    public java.util.List<InvoiceResponse> list(
            @org.springframework.web.bind.annotation.RequestParam(required = false) UUID contractId,
            @org.springframework.web.bind.annotation.RequestParam(required = false) UUID roomId,
            @org.springframework.web.bind.annotation.RequestParam String period, Authentication authentication) {
        if ((contractId == null) == (roomId == null)) {
            throw new org.springframework.web.server.ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "CONTRACT_OR_ROOM_REQUIRED");
        }
        return roomId != null ? service.listByRoom(roomId, period, authentication)
                : service.list(contractId, period, authentication);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public InvoiceResponse create(
            @Valid @RequestBody InvoiceRequest request,
            Authentication authentication) {

        return service.create(request, authentication);
    }

    @GetMapping("/{id}")
    public InvoiceResponse findById(
            @PathVariable("id") UUID id,
            Authentication authentication) {

        return service.findById(id, authentication);
    }
    public record CancellationRequest(
            @jakarta.validation.constraints.NotBlank
            @jakarta.validation.constraints.Size(max = 500) String reason) {}

    @PostMapping("/{id}/cancel")
    public InvoiceResponse cancel(@PathVariable UUID id, @Valid @RequestBody CancellationRequest request,
            Authentication authentication) {
        return service.cancel(id, request.reason(), authentication);
    }

    @PostMapping("/{id}/issue")
    public InvoiceResponse issue(
            @PathVariable("id") UUID id,
            Authentication authentication) {

        return service.issue(id, authentication);
    }
}