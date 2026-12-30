package com.rental.payment.controller;

import com.rental.payment.service.SettlementDepositEvidenceService;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class RoomHoldDepositInternalController {
    private final SettlementDepositEvidenceService deposits;

    public RoomHoldDepositInternalController(SettlementDepositEvidenceService deposits) {
        this.deposits = deposits;
    }

    @GetMapping("/internal/room-holds/{holdId}/deposit-approval")
    public SettlementDepositEvidenceService.HoldApprovalEvidence approvalEvidence(@PathVariable UUID holdId) {
        return deposits.forHoldApproval(holdId);
    }
}
