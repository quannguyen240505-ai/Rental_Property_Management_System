package com.rental.rental.dto;
import java.util.List;
import java.util.UUID;
public record DepositHoldRequest(
        UUID operationId,
        UUID checkoutId,
        long expectedBalanceVersion,
        long amount,
        List<ReceiptAllocation> receipts
) {
    public record ReceiptAllocation(
            UUID sourceReceiptId,
            long amount
    ) {}
}