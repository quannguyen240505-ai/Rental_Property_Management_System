package com.rental.property.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.UUID;

public record ApprovalReadinessResponse(
        UUID holdId, UUID roomId, OffsetDateTime expiresAt, boolean eligible, Reason reasonCode,
        @JsonInclude(JsonInclude.Include.NON_NULL) String verificationReference) {
    public enum Reason {
        ELIGIBLE,
        HOLD_EXPIRED,
        HOLD_NOT_APPROVABLE,
        ROOM_NOT_RESERVED_PENDING,
        RECEIPT_NOT_FOUND,
        RECEIPT_NOT_OWNER_VERIFIED,
        CUSTOMER_CONFIRMATION_REQUIRED,
        CASH_HANDOVER_REQUIRED,
        CASH_HANDOVER_NOT_RECONCILED,
        UNKNOWN_COLLECTOR_ROLE,
        RECEIPT_NOT_USABLE,
        RECEIPT_HOLD_MISMATCH
    }
}
