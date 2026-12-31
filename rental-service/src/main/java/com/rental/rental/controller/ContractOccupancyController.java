
package com.rental.rental.controller;

import com.rental.rental.dto.RecordOccupancyRequest;
import com.rental.rental.entity.ContractOccupancyInterval;
import com.rental.rental.service.ContractOccupancyService;
import com.rental.rental.dto.CloseOccupancyRequest;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/contracts/{contractId}/occupancy")
public class ContractOccupancyController {

    private final ContractOccupancyService service;

    public ContractOccupancyController(
            ContractOccupancyService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<OccupancyResponse> record(
            @PathVariable UUID contractId,
            @RequestBody RecordOccupancyRequest request) {

        if (request == null ||
                request.occupantId() == null ||
                request.primary() == null ||
                request.occupiedFrom() == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "occupantId, primary and occupiedFrom are required");
        }

        ContractOccupancyInterval saved = service.record(
                contractId,
                request.occupantId(),
                request.primary(),
                request.occupiedFrom(),
                request.occupiedToExclusive()
        );

        return ResponseEntity.status(HttpStatus.CREATED)
                .body(OccupancyResponse.from(saved));
    }

    @GetMapping
    public List<OccupancyResponse> list(@PathVariable UUID contractId) {
        return service.list(contractId).stream().map(OccupancyResponse::from).toList();
    }

    @GetMapping("/{intervalId}")
    public OccupancyResponse read(@PathVariable UUID contractId, @PathVariable UUID intervalId) {
        return OccupancyResponse.from(service.read(contractId, intervalId));
    }

    @PatchMapping("/{intervalId}/close")
    public ResponseEntity<OccupancyResponse> close(
            @PathVariable UUID contractId,
            @PathVariable UUID intervalId,
            @RequestBody CloseOccupancyRequest request) {

        if (request == null ||
                request.occupiedToExclusive() == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "occupiedToExclusive is required");
        }

        ContractOccupancyInterval saved = service.close(
                contractId,
                intervalId,
                request.occupiedToExclusive()
        );

        return ResponseEntity.ok(OccupancyResponse.from(saved));
    }

    public record OccupancyResponse(
            UUID occupantId,
            Boolean primary,
            LocalDate occupiedFrom,
            LocalDate occupiedToExclusive,
            UUID intervalId
    ) {
        private static OccupancyResponse from(ContractOccupancyInterval interval) {
            return new OccupancyResponse(interval.getOccupantId(), interval.getPrimary(),
                    interval.getOccupiedFrom(), interval.getOccupiedToExclusive(), interval.getId());
        }
    }

}
