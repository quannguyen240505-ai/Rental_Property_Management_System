package com.rental.billing.controller;

import com.rental.billing.service.SettlementApprovalService;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/settlements")
public class SettlementApprovalController {
    private final SettlementApprovalService service;
    public SettlementApprovalController(SettlementApprovalService service) { this.service = service; }
    @GetMapping("/preview")
    public SettlementApprovalService.Preview preview(@RequestParam UUID checkoutId,
            @RequestParam UUID finalInvoiceId, Authentication actor) {
        return service.preview(checkoutId, finalInvoiceId, actor);
    }
    @PostMapping("/approve")
    public SettlementApprovalService.Preview approve(@RequestBody SettlementApprovalService.ApprovalRequest request,
            Authentication actor) { return service.approve(request, actor); }
}