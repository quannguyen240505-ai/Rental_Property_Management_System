package com.rental.rental.dto;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.List;
import java.util.UUID;
public record DepositApplyRequest(
        @NotNull UUID operationId,
        @NotNull UUID checkoutId,
        @NotNull @PositiveOrZero Long expectedBalanceVersion,
        @NotNull @PositiveOrZero Long debtOffsetAmount,
        @NotNull @PositiveOrZero Long deductionOffsetAmount,
        @NotNull @PositiveOrZero Long refundPaidAmount,
        @NotNull List<String> billingLedgerReferences,
        @NotNull List<String> paymentEvidenceReferences
) {}
