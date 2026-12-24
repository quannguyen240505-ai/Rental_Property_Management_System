package com.rental.rental.dto;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
public record InternalFinanceCompletionRequest(
        @NotNull UUID operationId,
        @NotNull UUID checkoutId,
        @NotNull UUID settlementId
) {}
