package com.rental.billing.controller;

import com.rental.billing.service.SettlementTerminalService;
import com.rental.billing.service.SettlementTerminalStore;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/settlements/{settlementId}")
public class SettlementTerminalController {
    private final SettlementTerminalService service;
    public SettlementTerminalController(SettlementTerminalService service){this.service=service;}
    @PostMapping("/complete")
    public SettlementTerminalStore.Operation complete(@PathVariable UUID settlementId,Authentication actor){return service.complete(settlementId,actor);}
    @PostMapping("/cancel")
    public SettlementTerminalStore.Operation cancel(@PathVariable UUID settlementId,Authentication actor){return service.cancel(settlementId,actor);}
}