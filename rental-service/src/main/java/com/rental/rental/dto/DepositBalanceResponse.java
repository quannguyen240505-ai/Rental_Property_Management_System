package com.rental.rental.dto;
import java.util.List;
import java.util.UUID;
public record DepositBalanceResponse(
        UUID contractId,
        long balanceVersion,
        String currency,
        long totalAppliedAmount,
        long heldAmount,
        long consumedAmount,
        long refundedAmount,
        long availableAmount,
        List<ReceiptBalance> receipts
) {
    public record ReceiptBalance(
            UUID sourceReceiptId,
            long appliedAmount,
            long remainingAmount
    ) {}
}
