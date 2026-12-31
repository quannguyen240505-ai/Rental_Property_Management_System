package com.rental.billing.controller;

import com.rental.billing.service.SettlementLedgerService;
import com.rental.billing.service.SettlementLedgerStore;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
public class SettlementLedgerController {
    private final SettlementLedgerService service;
    private final SettlementLedgerStore store;
    public SettlementLedgerController(SettlementLedgerService service,SettlementLedgerStore store) {this.service=service;this.store=store;}
    @GetMapping("/api/settlements/{settlementId}/ledger")
    public SettlementLedgerStore.Verification read(@PathVariable UUID settlementId,Authentication actor){return service.read(settlementId,actor);}
    @GetMapping("/api/settlements/{settlementId}/ledger/progress")
    public SettlementLedgerService.Progress progress(@PathVariable UUID settlementId, Authentication actor) {
        return service.readProgress(settlementId, actor);
    }
    @PostMapping("/api/settlements/{settlementId}/ledger")
    public SettlementLedgerService.Progress advance(@PathVariable UUID settlementId,Authentication actor){return service.advance(settlementId,actor);}
    @GetMapping("/internal/settlements/{settlementId}/verification")
    public SettlementLedgerStore.Verification verification(@PathVariable UUID settlementId){return store.verification(settlementId);}
}
