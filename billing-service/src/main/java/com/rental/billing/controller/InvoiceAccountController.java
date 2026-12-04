package com.rental.billing.controller;

import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.service.*;

@RestController
public class InvoiceAccountController {
    private final ManualInvoicePaymentService manual;
    private final InvoiceAccountService accounts;
    public InvoiceAccountController(ManualInvoicePaymentService manual,InvoiceAccountService accounts) {this.manual=manual;this.accounts=accounts;}
    @PostMapping("/api/invoices/{id}/manual-payments")
    public InvoiceResponse pay(@PathVariable UUID id,@Valid @RequestBody ManualInvoicePaymentService.Request request,Authentication auth) {
        return manual.apply(id,request,auth);
    }
    @GetMapping("/api/invoices/{id}/manual-payments/{key}")
    public InvoiceResponse findPayment(@PathVariable UUID id,@PathVariable UUID key,Authentication auth) {
        return manual.findApplied(id,key,auth);
    }
    @GetMapping("/api/invoices/me")
    public InvoiceAccountService.Page mine(@RequestParam(defaultValue="0") int page,@RequestParam(defaultValue="20") int size,Authentication auth) {
        return accounts.mine(page,size,auth);
    }
    @GetMapping("/api/invoices/{id}/payment-history")
    public List<InvoiceAccountService.PaymentHistoryEntry> paymentHistory(
            @PathVariable UUID id, Authentication auth) {
        return accounts.paymentHistory(id, auth);
    }
    @GetMapping("/api/debts")
    public InvoiceAccountService.DebtSummary debts(Authentication auth) {return accounts.debts(auth,false);}
    @GetMapping("/api/debts/me")
    public InvoiceAccountService.DebtSummary myDebts(Authentication auth) {return accounts.debts(auth,true);}
}
