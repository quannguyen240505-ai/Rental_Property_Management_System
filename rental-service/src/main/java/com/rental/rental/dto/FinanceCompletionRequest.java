package com.rental.rental.dto;
import java.util.UUID;
public record FinanceCompletionRequest(
        UUID operationId,
        UUID checkoutId
) {}
