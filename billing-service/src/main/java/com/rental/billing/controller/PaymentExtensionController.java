package com.rental.billing.controller;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.rental.billing.service.PaymentExtensionService;
import com.rental.billing.service.PaymentExtensionService.Decision;
import com.rental.billing.service.PaymentExtensionService.Extension;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/invoices/{invoiceId}/payment-extensions")
public class PaymentExtensionController {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Request(@NotBlank @Size(max = 500) String reason, @NotNull LocalDate requestedDueDate) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Review(@NotBlank @Size(max = 500) String reviewReason) {}

    private final PaymentExtensionService service;

    public PaymentExtensionController(PaymentExtensionService service) {
        this.service = service;
    }

    @GetMapping
    public List<Extension> history(@PathVariable UUID invoiceId, Authentication authentication) {
        return service.history(invoiceId, authentication);
    }

    @GetMapping("/details")
    public PaymentExtensionService.Details details(@PathVariable UUID invoiceId, Authentication authentication) {
        return service.details(invoiceId, authentication);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Extension create(@PathVariable UUID invoiceId, @Valid @RequestBody Request request,
            Authentication authentication) {
        return service.request(invoiceId, request.reason(), request.requestedDueDate(), authentication);
    }

    @PostMapping("/{requestId}/approve")
    public Extension approve(@PathVariable UUID invoiceId, @PathVariable UUID requestId,
            @Valid @RequestBody Review review, Authentication authentication) {
        return service.review(invoiceId, requestId, Decision.APPROVED, review.reviewReason(), authentication);
    }

    @PostMapping("/{requestId}/reject")
    public Extension reject(@PathVariable UUID invoiceId, @PathVariable UUID requestId,
            @Valid @RequestBody Review review, Authentication authentication) {
        return service.review(invoiceId, requestId, Decision.REJECTED, review.reviewReason(), authentication);
    }
}
