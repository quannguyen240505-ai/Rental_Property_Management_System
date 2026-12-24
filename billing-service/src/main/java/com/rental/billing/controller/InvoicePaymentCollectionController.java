package com.rental.billing.controller;

import com.rental.billing.service.InvoicePaymentCollectionService;
import com.rental.billing.service.InvoicePaymentCollectionVerificationService;
import com.rental.billing.service.ManualInvoicePaymentService;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InvoicePaymentCollectionController {
    private final InvoicePaymentCollectionService collections;
    private final InvoicePaymentCollectionVerificationService verification;

    public InvoicePaymentCollectionController(InvoicePaymentCollectionService collections,
            InvoicePaymentCollectionVerificationService verification) {
        this.collections = collections;
        this.verification = verification;
    }

    @PostMapping("/api/invoices/{id}/payment-collections")
    public InvoicePaymentCollectionService.Collection record(@PathVariable UUID id,
            @Valid @RequestBody ManualInvoicePaymentService.Request request, Authentication auth) {
        return collections.record(id, request, auth);
    }

    @GetMapping("/api/invoices/{id}/payment-collections")
    public java.util.List<InvoicePaymentCollectionVerificationService.CollectionView> list(
            @PathVariable UUID id, Authentication auth) {
        return verification.list(id, auth);
    }

    @PostMapping("/api/invoices/{id}/payment-collections/{collectionId}/verify")
    public InvoicePaymentCollectionVerificationService.VerificationResult verify(@PathVariable UUID id,
            @PathVariable UUID collectionId,
            @Valid @RequestBody InvoicePaymentCollectionVerificationService.VerificationRequest request,
            Authentication auth) {
        return verification.verify(id, collectionId, request, auth);
    }
}
