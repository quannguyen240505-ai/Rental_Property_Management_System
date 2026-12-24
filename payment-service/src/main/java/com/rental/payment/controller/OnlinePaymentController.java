package com.rental.payment.controller;

import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import com.rental.payment.repository.OnlinePaymentRepository.Transaction;
import com.rental.payment.service.OnlinePaymentService;

@RestController
@RequestMapping("/api/payments/transactions")
public class OnlinePaymentController {
    public record Create(@NotNull UUID invoiceId, @NotNull @Positive Long amount) {}

    private final OnlinePaymentService payments;

    public OnlinePaymentController(OnlinePaymentService payments) {
        this.payments = payments;
    }

    @PostMapping
    public ResponseEntity<Transaction> start(@RequestHeader("Idempotency-Key") UUID key,
                                             @Valid @RequestBody Create request, Authentication actor) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .body(payments.start(request.invoiceId(), request.amount(), key, actor));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Transaction> find(@PathVariable UUID id, Authentication actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(payments.find(id, actor));
    }
}
