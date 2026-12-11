package com.rental.billing.controller;

import java.math.BigDecimal;
import java.util.UUID;

import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.InvoicePaymentReservationService.Reservation;
import com.rental.billing.service.InvoicePaymentReservationService.Request;
import com.rental.billing.service.InvoicePaymentReservationService.TerminalStatus;
import com.rental.billing.service.InvoicePaymentReservationService.VerifiedClosure;
import jakarta.validation.Valid;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal/payment-reservations")
public class PaymentReservationInternalController {
    private final InvoicePaymentReservationService reservations;

    public PaymentReservationInternalController(InvoicePaymentReservationService reservations) {
        this.reservations = reservations;
    }

    @PutMapping("/{paymentTransactionId}")
    public Reservation reserve(@PathVariable UUID paymentTransactionId, @Valid @RequestBody ReserveRequest body) {
        return reservations.reserve(new Request(body.invoiceId(), paymentTransactionId,
                body.tenantUserId(), body.amount(), body.currency()));
    }

    @GetMapping("/{paymentTransactionId}")
    public Reservation find(@PathVariable UUID paymentTransactionId) {
        return reservations.find(paymentTransactionId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "RESERVATION_NOT_FOUND"));
    }

    @PostMapping("/{paymentTransactionId}/prepare")
    public Reservation prepare(@PathVariable UUID paymentTransactionId, @Valid @RequestBody PrepareRequest body) {
        return reservations.prepareCheckout(paymentTransactionId, body.reservationId());
    }

    @PostMapping("/{paymentTransactionId}/release")
    public Reservation release(@PathVariable UUID paymentTransactionId, @Valid @RequestBody ReleaseRequest body) {
        if (!paymentTransactionId.equals(body.paymentTransactionId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "PAYMENT_TRANSACTION_ID_MISMATCH");
        }
        if (body.reason() == ReleaseReason.NO_PROVIDER_ATTEMPT) {
            if (body.status() != null || body.amountReceived() != null || body.evidenceReference() != null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "UNEXPECTED_PROVIDER_EVIDENCE");
            }
            return reservations.releaseBeforeCheckout(paymentTransactionId, body.reservationId());
        }
        if (body.status() == null || body.amountReceived() == null || body.amountReceived().signum() != 0
                || body.evidenceReference() == null || body.evidenceReference().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "ZERO_FUNDS_EVIDENCE_REQUIRED");
        }
        return reservations.releaseAfterVerifiedClosure(paymentTransactionId, body.reservationId(),
                new VerifiedClosure(paymentTransactionId, body.status(), 0, body.evidenceReference()));
    }

    public record ReserveRequest(
            @NotNull UUID invoiceId,
            @NotNull UUID tenantUserId,
            @Positive long amount,
            @NotBlank @Pattern(regexp = "VND") String currency) {}

    public record PrepareRequest(@NotNull UUID reservationId) {}

    public enum ReleaseReason { NO_PROVIDER_ATTEMPT }

    public record ReleaseRequest(
            @NotNull UUID reservationId,
            @NotNull UUID paymentTransactionId,
            ReleaseReason reason,
            TerminalStatus status,
            BigDecimal amountReceived,
            @Size(max = 120) String evidenceReference) {}
}
