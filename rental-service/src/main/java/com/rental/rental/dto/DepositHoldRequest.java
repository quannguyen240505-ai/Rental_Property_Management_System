package com.rental.rental.dto;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.List;
import java.util.UUID;
public record DepositHoldRequest(
        @NotNull UUID operationId,
        @NotNull UUID checkoutId,
        @NotNull @PositiveOrZero Long expectedBalanceVersion,
        @NotNull @Positive Long amount,
        @NotEmpty List<@NotNull @Valid ReceiptAllocation> receipts
) {
    /*
     * Preserve existing Java callers that use primitive
     * balance versions and amounts.
     */
    public DepositHoldRequest(
            UUID operationId,
            UUID checkoutId,
            long expectedBalanceVersion,
            long amount,
            List<ReceiptAllocation> receipts) {
        this(
                operationId,
                checkoutId,
                Long.valueOf(expectedBalanceVersion),
                Long.valueOf(amount),
                receipts);
    }
    public record ReceiptAllocation(
            @NotNull UUID sourceReceiptId,
            @NotNull @Positive Long amount
    ) {
        public ReceiptAllocation(
                UUID sourceReceiptId,
                long amount) {
            this(sourceReceiptId, Long.valueOf(amount));
        }
    }
}
