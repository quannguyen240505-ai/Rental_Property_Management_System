package com.rental.billing.controller;

import com.rental.billing.service.SettlementExecutionService;
import com.rental.billing.service.SettlementExecutionStore;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/settlements/{settlementId}/execution")
public class SettlementExecutionController {
    private final SettlementExecutionService service;
    public SettlementExecutionController(SettlementExecutionService service) { this.service = service; }
    @GetMapping
    public SettlementExecutionStore.State read(@PathVariable UUID settlementId, Authentication actor) {
        return service.read(settlementId, actor);
    }
    @PostMapping
    public SettlementExecutionStore.State start(@PathVariable UUID settlementId, Authentication actor) {
        return service.start(settlementId, actor);
    }
}