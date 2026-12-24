
package com.rental.rental.controller;

import com.rental.rental.dto.BillingPeriodResponse;
import com.rental.rental.dto.CreateBillingPeriodRequest;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.service.BillingPeriodCreationService;
import com.rental.rental.service.BillingPeriodQueryService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;
import java.util.List;

@RestController
@RequestMapping("/api/contracts/{contractId}/billing-periods")
public class BillingPeriodController {

    private final BillingPeriodCreationService service;
    private final BillingPeriodQueryService queryService;

    public BillingPeriodController(
            BillingPeriodCreationService service,
            BillingPeriodQueryService queryService) {
        this.service = service;
        this.queryService = queryService;
    }

    @PostMapping
    public ResponseEntity<BillingPeriodResponse> create(
            @PathVariable UUID contractId,
            @RequestBody CreateBillingPeriodRequest request) {

        if (request == null ||
                request.periodNumber() == null ||
                request.periodNumber() < 2 ||
                request.periodNumber() > 1200) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "periodNumber must be between 2 and 1200");
        }

        BillingPeriodSnapshot saved =
                service.createNextPeriod(
                        contractId,
                        request.periodNumber());

        BillingPeriodResponse response =
                new BillingPeriodResponse(
                        contractId,
                        saved.getPeriodNumber(),
                        saved.getPeriodStart(),
                        saved.getPeriodEndExclusive(),
                        saved.getRentAmount(),
                        saved.getTermsVersion(),
                        saved.getOccupancyCertified()
                );

        return ResponseEntity
                .status(HttpStatus.CREATED)
                .body(response);
    }
    @GetMapping
    public ResponseEntity<List<BillingPeriodResponse>> list(
            @PathVariable UUID contractId) {
        return ResponseEntity.ok(queryService.list(contractId));
    }
}
