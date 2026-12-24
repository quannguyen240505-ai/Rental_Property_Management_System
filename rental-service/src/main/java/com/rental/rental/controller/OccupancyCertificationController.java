
package com.rental.rental.controller;

import com.rental.rental.dto.CertifyOccupancyRequest;
import com.rental.rental.dto.OccupancyCertificationResponse;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.service.OccupancyCertificationService;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@RestController
@RequestMapping(
        "/api/contracts/{contractId}/billing-context"
)
public class OccupancyCertificationController {

    private final OccupancyCertificationService service;

    public OccupancyCertificationController(
            OccupancyCertificationService service) {
        this.service = service;
    }

    @PostMapping("/{periodNumber}/certify")
    public ResponseEntity<OccupancyCertificationResponse> certify(
            @PathVariable UUID contractId,
            @PathVariable int periodNumber,
            @RequestBody CertifyOccupancyRequest request) {

        if (request == null || !request.confirmed()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Explicit confirmation is required");
        }

        BillingPeriodSnapshot snapshot =
                service.certify(
                        contractId,
                        periodNumber,
                        true,
                        request.certificationNote());

        return ResponseEntity.ok(
                new OccupancyCertificationResponse(
                        contractId,
                        snapshot.getPeriodNumber(),
                        snapshot.getPeriodStart(),
                        snapshot.getPeriodEndExclusive(),
                        snapshot.getOccupancyCertified()
                )
        );
    }
}
