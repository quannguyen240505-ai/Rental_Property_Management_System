package com.rental.rental.controller;
import com.rental.rental.dto.*;
import com.rental.rental.service.*;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
@RestController
@RequestMapping("/internal/contracts/{contractId}")
public class InternalRentalFinanceController {
    private final RentalFinanceQueryService queries;
    private final RentalDepositBalanceService balances;
    private final RentalDepositHoldService holds;
    private final RentalDepositSettlementService settlements;
    private final RentalFinanceCompletionService completions;
    public InternalRentalFinanceController(
            RentalFinanceQueryService queries,
            RentalDepositBalanceService balances,
            RentalDepositHoldService holds,
            RentalDepositSettlementService settlements,
            RentalFinanceCompletionService completions) {
        this.queries = queries;
        this.balances = balances;
        this.holds = holds;
        this.settlements = settlements;
        this.completions = completions;
    }
    @GetMapping("/checkout-context")
    public CheckoutContextResponse checkoutContext(
            @PathVariable UUID contractId) {
        return queries.checkoutContext(contractId);
    }
    @GetMapping("/deposit-balance")
    public DepositBalanceResponse depositBalance(
            @PathVariable UUID contractId) {
        return balances.getBalance(contractId);
    }
    @PutMapping("/deposit-holds/{settlementId}")
    public FinanceOperationAckResponse hold(
            @PathVariable UUID contractId,
            @PathVariable UUID settlementId,
            @Valid @RequestBody DepositHoldRequest request) {
        return holds.hold(
                contractId, settlementId, request);
    }
    @PostMapping("/deposit-holds/{settlementId}/apply")
    public FinanceOperationAckResponse apply(
            @PathVariable UUID contractId,
            @PathVariable UUID settlementId,
            @Valid @RequestBody DepositApplyRequest request) {
        return settlements.apply(
                contractId, settlementId, request);
    }
    @PostMapping("/deposit-holds/{settlementId}/release")
    public FinanceOperationAckResponse release(
            @PathVariable UUID contractId,
            @PathVariable UUID settlementId,
            @Valid @RequestBody DepositReleaseRequest request) {
        return settlements.release(
                contractId, settlementId, request);
    }
    @PostMapping("/finance-completion")
    public FinanceOperationAckResponse complete(
            @PathVariable UUID contractId,
            @Valid @RequestBody
                    InternalFinanceCompletionRequest request) {
        return completions.complete(
                contractId,
                request.settlementId(),
                new FinanceCompletionRequest(
                        request.operationId(),
                        request.checkoutId())
        );
    }
    @GetMapping("/finance-operations/{operationId}")
    public FinanceOperationAckResponse operation(
            @PathVariable UUID contractId,
            @PathVariable UUID operationId) {
        return queries.operation(
                contractId, operationId);
    }
}
