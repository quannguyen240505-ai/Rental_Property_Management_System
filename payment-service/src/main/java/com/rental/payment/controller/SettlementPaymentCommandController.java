package com.rental.payment.controller;

import com.rental.payment.service.SettlementPaymentEvidenceService;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Plan registration and manual evidence only; no money transfer. Disabled until ledger integration is ready. */
@RestController
public class SettlementPaymentCommandController {
    public record Fence(UUID cancellationFenceId,SettlementPaymentEvidenceService.Plan plan) {
        public Fence(UUID cancellationFenceId){this(cancellationFenceId,null);}
    }
    private final SettlementPaymentEvidenceService service;
    private final boolean enabled;
    public SettlementPaymentCommandController(SettlementPaymentEvidenceService service,
            @Value("${payment.settlement.writes-enabled:false}") boolean enabled) {
        this.service = service; this.enabled = enabled;
    }
    @PutMapping("/internal/settlements/{settlementId}/payment-plan")
    public SettlementPaymentEvidenceService.Verification register(@PathVariable UUID settlementId,
            @RequestBody SettlementPaymentEvidenceService.Plan plan) {
        requireEnabled();
        if (plan == null || !settlementId.equals(plan.settlementId()))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "PAYMENT_PLAN_ID_MISMATCH");
        return service.registerTrustedPlan(plan);
    }
    @PutMapping("/internal/settlements/{settlementId}/cancellation-fence")
    public SettlementPaymentEvidenceService.Verification cancel(@PathVariable UUID settlementId, @RequestBody Fence request) {
        requireEnabled();
        if (request == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "CANCELLATION_FENCE_REQUIRED");
        if(request.plan()!=null) {
            if(!settlementId.equals(request.plan().settlementId()))throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"PAYMENT_PLAN_ID_MISMATCH");
            return service.fenceTrustedPlan(request.plan(),request.cancellationFenceId());
        }
        return service.fenceTrustedCancellation(settlementId, request.cancellationFenceId());
    }
    @PostMapping("/api/payments/settlements/{settlementId}/confirm")
    public SettlementPaymentEvidenceService.Verification confirm(@PathVariable UUID settlementId,
            @RequestBody SettlementPaymentEvidenceService.Confirm request, Authentication actor) {
        requireEnabled();
        return service.confirm(settlementId, request, actor);
    }
    private void requireEnabled() {
        if (!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "SETTLEMENT_PAYMENT_WRITES_DISABLED");
    }
}