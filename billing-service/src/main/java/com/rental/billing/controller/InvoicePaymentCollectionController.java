package com.rental.billing.controller;

import com.rental.billing.service.InvoicePaymentCollectionService;
import com.rental.billing.service.ManualInvoicePaymentService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InvoicePaymentCollectionController {
    private final InvoicePaymentCollectionService collections;

    public InvoicePaymentCollectionController(InvoicePaymentCollectionService collections) {
        this.collections = collections;
    }

    @PostMapping("/api/invoices/{id}/payment-collections")
    public InvoicePaymentCollectionService.Collection record(@PathVariable UUID id,
            @Valid @RequestBody ManualInvoicePaymentService.Request request, Authentication auth) {
        return collections.record(id, request, auth);
    }
}
