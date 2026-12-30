package com.rental.billing.controller;

import com.rental.billing.service.PartialPaymentApprovalService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/invoices/{id}/partial-payment-approvals")
public class PartialPaymentApprovalController {
    private final PartialPaymentApprovalService approvals;

    public PartialPaymentApprovalController(PartialPaymentApprovalService approvals) {
        this.approvals = approvals;
    }

    @PutMapping("/{approvalId}")
    public PartialPaymentApprovalService.Approval approve(@PathVariable UUID id, @PathVariable UUID approvalId,
            @Valid @RequestBody PartialPaymentApprovalService.Request request, Authentication auth) {
        return approvals.approve(id, approvalId, request, auth);
    }

    @GetMapping
    public List<PartialPaymentApprovalService.Approval> list(@PathVariable UUID id, Authentication auth) {
        return approvals.list(id, auth);
    }
}
