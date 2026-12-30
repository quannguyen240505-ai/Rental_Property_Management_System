package com.rental.billing.controller;

import com.rental.billing.service.SettlementDraftService;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/settlements/drafts")
public class SettlementDraftController {
    private final SettlementDraftService drafts;

    public SettlementDraftController(SettlementDraftService drafts) { this.drafts = drafts; }

    @PutMapping
    public SettlementDraftService.Draft save(@RequestBody SettlementDraftService.Request request, Authentication actor) {
        return drafts.save(request, actor);
    }

    @GetMapping
    public SettlementDraftService.Draft get(@RequestParam UUID checkoutId, Authentication actor) {
        return drafts.get(checkoutId, actor);
    }
}
