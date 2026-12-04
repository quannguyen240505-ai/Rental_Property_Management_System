package com.rental.payment.controller;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import com.rental.payment.service.CashHandoverService;

@RestController
@RequestMapping("/api/cash-handovers")
public class CashHandoverController {
    public record CreateRequest(List<UUID> receiptIds) {}

    private final CashHandoverService service;

    public CashHandoverController(CashHandoverService service) {
        this.service = service;
    }

    @GetMapping("/available")
    public List<?> available(Authentication actor) {
        return service.available(actor);
    }

    @GetMapping
    public List<CashHandoverService.HandoverDetails> list(Authentication actor) {
        return service.list(actor);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CashHandoverService.HandoverDetails create(@RequestBody CreateRequest request, Authentication actor) {
        return service.create(request.receiptIds(), actor);
    }

    @PostMapping("/{id}/reconcile")
    public CashHandoverService.HandoverDetails reconcile(@PathVariable UUID id, Authentication actor) {
        return service.reconcile(id, actor);
    }
}
