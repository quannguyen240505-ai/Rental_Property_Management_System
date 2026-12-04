package com.rental.rental.controller;

import com.rental.rental.dto.ContractBillingContextResponse;
import com.rental.rental.service.ContractBillingContextService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/contracts/{contractId}/billing-context")
public class ContractBillingContextController {
    private final ContractBillingContextService service;

    public ContractBillingContextController(ContractBillingContextService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<ContractBillingContextResponse> get(
            @PathVariable UUID contractId,
            @RequestParam int periodNumber) {
        return ResponseEntity.ok(service.get(contractId, periodNumber));
    }
}
