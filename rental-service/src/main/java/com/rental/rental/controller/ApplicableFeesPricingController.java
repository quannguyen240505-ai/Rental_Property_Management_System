package com.rental.rental.controller;
import com.rental.rental.service.ApplicableFeesPricingService;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;
@RestController
@RequestMapping("/api/contracts/{contractId}/applicable-fees")
public class ApplicableFeesPricingController {
    private final ApplicableFeesPricingService service;
    public ApplicableFeesPricingController(
            ApplicableFeesPricingService service) {
        this.service = service;
    }
    public record PreviewRequest(List<String> applicableFees) {
    }
    @PostMapping("/preview")
    public ApplicableFeesPricingService.Preview preview(
            @PathVariable UUID contractId,
            @RequestBody PreviewRequest request) {
        return service.preview(
                contractId,
                request.applicableFees());
    }
    @PostMapping("/confirm")
    public ApplicableFeesPricingService.Preview confirm(
            @PathVariable UUID contractId,
            @RequestBody ApplicableFeesPricingService.Confirmation request) {
        return service.confirm(contractId, request);
    }
}
