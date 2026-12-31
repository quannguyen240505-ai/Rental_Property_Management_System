package com.rental.rental.controller;

import com.rental.rental.dto.CancelDraftContractRequest;
import com.rental.rental.dto.CreateRentalContractRequest;
import com.rental.rental.dto.RentalContractResponse;
import com.rental.rental.dto.UpdateDraftContractRequest;
import com.rental.rental.service.DraftContractManagementService;
import com.rental.rental.service.RentalContractService;
import com.rental.rental.dto.DepositSummaryResponse;
import com.rental.rental.service.ContractDepositService;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.service.ContractActivationService;
import com.rental.rental.service.CheckoutSettlementService;
import com.rental.rental.dto.CheckoutRequest;
import com.rental.rental.dto.CheckoutSettlementResponse;

import jakarta.validation.Valid;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/contracts")
public class RentalContractController {

    private final RentalContractService contractService;
    private final DraftContractManagementService draftManagementService;
    private final ContractDepositService depositService;
    private final ContractActivationService activationService;
    private final CheckoutSettlementService checkoutService;

    public RentalContractController(
            RentalContractService contractService,
            DraftContractManagementService draftManagementService,
            ContractDepositService depositService,
            ContractActivationService activationService,
            CheckoutSettlementService checkoutService
    ) {
        this.contractService = contractService;
        this.draftManagementService = draftManagementService;
        this.depositService = depositService;
        this.activationService = activationService;
        this.checkoutService = checkoutService;
    }

    @PostMapping
    public ResponseEntity<RentalContractResponse> createDraft(
            @Valid @RequestBody CreateRentalContractRequest request) {

        RentalContractResponse response = contractService.createDraft(request);

        return ResponseEntity
                .status(HttpStatus.CREATED)
                .body(response);
    }

    @GetMapping("/{id}")
    public ResponseEntity<RentalContractResponse> getById(
            @PathVariable UUID id) {

        RentalContractResponse response = contractService.getById(id);

        return ResponseEntity.ok(response);
    }

    @GetMapping
    public ResponseEntity<List<RentalContractResponse>> getAll() {

        List<RentalContractResponse> responses = contractService.getAll();

        return ResponseEntity.ok(responses);
    }


    @GetMapping("/{id}/deposit-summary")
    public ResponseEntity<DepositSummaryResponse> getDepositSummary(
            @PathVariable UUID id
    ) {
        // Verify contract access before exposing deposit information.
        contractService.getById(id);

        DepositSummaryResponse response =
                depositService.getDepositSummary(id);

        return ResponseEntity.ok(response);
    }


    @PatchMapping("/{id}")
    public ResponseEntity<RentalContractResponse> editDraft(
            @PathVariable UUID id,
            @Valid @RequestBody UpdateDraftContractRequest request) {
        return ResponseEntity.ok(draftManagementService.editDraft(id, request));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<RentalContractResponse> cancelDraft(
            @PathVariable UUID id,
            @Valid @RequestBody CancelDraftContractRequest request) {
        return ResponseEntity.ok(draftManagementService.cancelDraft(id, request));
    }

    @PostMapping("/{id}/activate")
    public ResponseEntity<RentalContractResponse> activate(
            @PathVariable UUID id
    ) {
        RentalContract contract = activationService.activate(id);

        RentalContractResponse response = contractService.getById(contract.getId());

        return ResponseEntity.ok(response);
    }
    @PostMapping("/{id}/checkout")
    public ResponseEntity<CheckoutSettlementResponse> checkout(
            @PathVariable UUID id,
            @Valid @RequestBody CheckoutRequest request) {
        return ResponseEntity.ok(checkoutService.checkout(id, request));
    }

    @GetMapping("/{id}/settlement")
    public ResponseEntity<CheckoutSettlementResponse> getSettlement(@PathVariable UUID id) {
        return ResponseEntity.ok(checkoutService.getByContractId(id));
    }
}
