package com.rental.billing.controller;

import java.util.UUID;

import com.rental.billing.service.InvoicePaymentReservationService;
import com.rental.billing.service.InvoicePaymentReservationService.Reservation;
import com.rental.billing.service.InvoicePaymentReservationService.Request;
import com.rental.billing.service.InvoicePaymentReservationService.TerminalStatus;
import com.rental.billing.service.InvoicePaymentReservationService.VerifiedClosure;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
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

    /** Only verified terminal zero-funds evidence can resolve a started provider checkout. */
    @PostMapping("/{paymentTransactionId}/release")
    public Reservation release(@PathVariable UUID paymentTransactionId, @Valid @RequestBody ReleaseRequest body) {
        return reservations.releaseAfterVerifiedClosure(paymentTransactionId, body.reservationId(),
                new VerifiedClosure(body.paymentTransactionId(), body.status(), body.amountReceived(),
                        body.evidenceReference()));
    }

    public record ReserveRequest(
            @NotNull UUID invoiceId,
            @NotNull UUID tenantUserId,
            @Positive long amount,
            @NotBlank @Pattern(regexp = "VND") String currency) {}

    public record PrepareRequest(@NotNull UUID reservationId) {}

    public record ReleaseRequest(
            @NotNull UUID reservationId,
            @NotNull UUID paymentTransactionId,
            @NotNull TerminalStatus status,
            @Min(0) @Max(0) long amountReceived,
            @NotBlank @Size(max = 120) String evidenceReference) {}
}
