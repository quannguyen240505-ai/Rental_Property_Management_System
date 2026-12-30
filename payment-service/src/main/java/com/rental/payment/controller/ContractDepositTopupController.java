package com.rental.payment.controller;

import java.util.*;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import com.rental.payment.repository.ContractDepositTopupRepository.Receipt;
import com.rental.payment.service.ContractDepositTopupService;

@RestController
@RequestMapping("/api/payments/contracts/{contractId}/deposit-topups")
public class ContractDepositTopupController {
    private final ContractDepositTopupService service;
    public ContractDepositTopupController(ContractDepositTopupService service) { this.service=service; }
    @GetMapping
    public List<Receipt> list(@PathVariable UUID contractId,Authentication auth) { return service.list(contractId,auth); }
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Receipt collect(@PathVariable UUID contractId,@Valid @RequestBody ContractDepositTopupService.Request request,Authentication auth) {
        return service.collect(contractId,request,auth);
    }
    @PostMapping("/{receiptId}/verify")
    public Receipt verify(@PathVariable UUID contractId,@PathVariable UUID receiptId,Authentication auth) {
        return service.verify(contractId,receiptId,auth);
    }
    @GetMapping("/{receiptId}/rental-eligibility")
    public ContractDepositTopupService.Eligibility eligibility(@PathVariable UUID contractId,@PathVariable UUID receiptId,Authentication auth) {
        return service.eligibility(contractId,receiptId,auth);
    }
}
