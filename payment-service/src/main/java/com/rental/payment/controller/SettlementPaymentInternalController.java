package com.rental.payment.controller;

import com.rental.payment.service.SettlementDepositEvidenceService;
import com.rental.payment.service.SettlementPaymentEvidenceService;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SettlementPaymentInternalController {
    private final SettlementDepositEvidenceService deposits;
    private final SettlementPaymentEvidenceService payments;
    public SettlementPaymentInternalController(SettlementDepositEvidenceService deposits, SettlementPaymentEvidenceService payments) {
        this.deposits = deposits;
        this.payments = payments;
    }
    @GetMapping("/internal/deposits/{receiptId}/verification")
    public SettlementDepositEvidenceService.Evidence deposit(@PathVariable UUID receiptId) { return deposits.verify(receiptId); }
    @GetMapping("/internal/settlements/{settlementId}/payment-verification")
    public SettlementPaymentEvidenceService.Verification payment(@PathVariable UUID settlementId) {
        return payments.verification(settlementId);
    }
}