package com.rental.rental.dto;
import java.time.Instant;
import java.util.UUID;
public record FinanceOperationAckResponse(
        UUID ackId,
        UUID operationId,
        UUID settlementId,
        UUID contractId,
        String status,
        Long amount,
        Instant committedAt
) {}