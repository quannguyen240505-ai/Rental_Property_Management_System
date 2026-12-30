package com.rental.rental.dto;

import java.util.List;
import java.util.UUID;

public record AppliedDepositsResponse(DepositSummaryResponse summary, List<AppliedReceipt> receipts) {
    public record AppliedReceipt(UUID depositId, UUID receiptId, String receiptCode, SourceType sourceType,
                                 long appliedAmount, Status status) {}
    public enum SourceType { HOLD, TOPUP, UNKNOWN }
    public enum Status { APPLIED }
}
