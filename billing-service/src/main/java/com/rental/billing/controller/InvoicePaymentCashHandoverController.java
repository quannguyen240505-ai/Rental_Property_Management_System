package com.rental.billing.controller;

import com.rental.billing.service.InvoicePaymentCashHandoverService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InvoicePaymentCashHandoverController {
    private final InvoicePaymentCashHandoverService handovers;

    public InvoicePaymentCashHandoverController(InvoicePaymentCashHandoverService handovers) {
        this.handovers = handovers;
    }

    @PostMapping("/api/invoices/{id}/payment-collections/{collectionId}/cash-handover")
    @ResponseStatus(HttpStatus.CREATED)
    public InvoicePaymentCashHandoverService.Handover request(@PathVariable UUID id,
            @PathVariable UUID collectionId,
            @Valid @RequestBody InvoicePaymentCashHandoverService.Request request, Authentication auth) {
        return handovers.request(id, collectionId, request, auth);
    }

    @GetMapping("/api/invoices/{id}/payment-collections/{collectionId}/cash-handover")
    public InvoicePaymentCashHandoverService.Handover get(@PathVariable UUID id,
            @PathVariable UUID collectionId, Authentication auth) {
        return handovers.get(id, collectionId, auth);
    }

    @PostMapping("/api/invoices/{id}/payment-collections/{collectionId}/cash-handover/confirm")
    public InvoicePaymentCashHandoverService.Handover confirm(@PathVariable UUID id,
            @PathVariable UUID collectionId,
            @Valid @RequestBody InvoicePaymentCashHandoverService.ConfirmationRequest request,
            Authentication auth) {
        return handovers.confirm(id, collectionId, request, auth);
    }
}
