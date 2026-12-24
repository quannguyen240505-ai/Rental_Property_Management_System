package com.rental.billing.controller;

import java.util.UUID;

import com.rental.billing.service.OnlineInvoicePaymentService;
import com.rental.billing.service.OnlineInvoicePaymentService.Ack;
import com.rental.billing.service.OnlineInvoicePaymentService.Decision;
import com.rental.billing.service.OnlineInvoicePaymentService.PaymentSucceeded;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal/online-payment-applications")
public class OnlinePaymentApplicationInternalController {
    private final OnlineInvoicePaymentService onlinePayments;

    public OnlinePaymentApplicationInternalController(OnlineInvoicePaymentService onlinePayments) {
        this.onlinePayments = onlinePayments;
    }

    @PostMapping
    public Ack apply(@Valid @RequestBody ApplyRequest body) {
        Decision decision = onlinePayments.applyVerified(body.toEvent());
        if (decision.ack() == null) {
            // applyVerified is REQUIRES_NEW: its durable conflict decision commits before this mapping.
            throw new ResponseStatusException(HttpStatus.CONFLICT, decision.conflictReason());
        }
        return decision.ack();
    }

    @GetMapping("/{eventId}")
    public Ack findAck(@PathVariable UUID eventId) {
        return onlinePayments.findAck(eventId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "PAYMENT_ACK_NOT_FOUND"));
    }

    /** The service retains semantic evidence conflicts for reconciliation; only missing identity is malformed JSON. */
    public record ApplyRequest(
            @NotNull UUID eventId,
            String eventType,
            int schemaVersion,
            @NotNull UUID paymentTransactionId,
            @NotNull UUID invoiceId,
            UUID propertyId,
            UUID reservationId,
            long amount,
            String currency,
            String provider,
            long orderCode,
            String paymentLinkId,
            String providerReference,
            java.time.Instant verifiedAt) {
        PaymentSucceeded toEvent() {
            return new PaymentSucceeded(eventId, eventType, schemaVersion, paymentTransactionId, invoiceId,
                    propertyId, reservationId, amount, currency, provider, orderCode, paymentLinkId,
                    providerReference, verifiedAt);
        }
    }
}
