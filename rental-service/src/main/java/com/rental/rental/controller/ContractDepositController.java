package com.rental.rental.controller;
import java.util.UUID;
import com.rental.rental.dto.*;
import com.rental.rental.service.ApplyContractDepositService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
@RestController
@RequestMapping("/api/contracts/{id}/deposits")
public class ContractDepositController {
    private final ApplyContractDepositService service;
    public ContractDepositController(ApplyContractDepositService service) {this.service=service;}
    @PostMapping
    public DepositSummaryResponse apply(@PathVariable UUID id, @Valid @RequestBody ApplyDepositRequest request) {
        return service.apply(id, request.receiptId());
    }
    @PostMapping("/topups")
    public DepositSummaryResponse applyTopup(@PathVariable UUID id, @Valid @RequestBody ApplyDepositRequest request) {
        return service.applyTopup(id, request.receiptId());
    }
}
