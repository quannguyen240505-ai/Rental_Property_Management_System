package com.rental.payment.controller;

import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.rental.payment.dto.request.CreateDepositReceiptRequest;
import com.rental.payment.dto.response.DepositReceiptResponse;
import com.rental.payment.service.DepositReceiptService;
import com.rental.payment.service.ContractDepositTopupService;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/deposit-receipts")
public class DepositReceiptController {

    private final DepositReceiptService service;
    private final ContractDepositTopupService topups;

    public DepositReceiptController(DepositReceiptService service, ContractDepositTopupService topups) {
        this.service = service;
        this.topups = topups;
    }

    @org.springframework.web.bind.annotation.GetMapping("/me")
    public java.util.List<DepositReceiptService.CustomerReceipt> mine(
            @RequestParam(defaultValue = "false") boolean includeTopups, Authentication authentication) {
        var holds = service.mine(authentication);
        return includeTopups ? Stream.concat(holds.stream(), topups.mine(authentication).stream()).toList() : holds;
    }

    @PostMapping("/{id}/topup-customer-confirm")
    public DepositReceiptService.CustomerReceipt confirmTopup(
            @org.springframework.web.bind.annotation.PathVariable UUID id, Authentication authentication) {
        return topups.confirmCash(id, authentication);
    }

    @PostMapping("/{id}/customer-confirm")
    public DepositReceiptService.CustomerReceipt confirm(
            @org.springframework.web.bind.annotation.PathVariable UUID id, Authentication authentication) {
        return service.confirmCustomer(id, authentication);
    }

    @org.springframework.web.bind.annotation.GetMapping("/{id}/history")
    public java.util.List<com.rental.payment.repository.DepositReceiptRepository.AuditEntry> history(
            @org.springframework.web.bind.annotation.PathVariable UUID id, Authentication authentication) {
        return service.history(id, authentication);
    }

    @org.springframework.web.bind.annotation.GetMapping
    public java.util.List<DepositReceiptResponse> byHold(
            @org.springframework.web.bind.annotation.RequestParam java.util.UUID holdId, Authentication authentication) {
        return service.byHold(holdId, authentication);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public DepositReceiptResponse create(
            @Valid @RequestBody CreateDepositReceiptRequest request,
            Authentication authentication) {

        return service.create(request, authentication);
    }
    @PostMapping("/{receiptId}/verify")
    public DepositReceiptResponse verify(
            @org.springframework.web.bind.annotation.PathVariable java.util.UUID receiptId,
            Authentication authentication) {
        return service.verifyOwner(receiptId, authentication);
    }

    @org.springframework.web.bind.annotation.GetMapping("/{receiptId}/rental-eligibility")
    public com.rental.payment.dto.response.RentalEligibilityResponse eligibility(
            @org.springframework.web.bind.annotation.PathVariable java.util.UUID receiptId,
            Authentication authentication) {
        return service.rentalEligibility(receiptId, authentication);
    }
}
