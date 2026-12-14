package com.rental.rental.dto;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.UUID;
public record DepositReleaseRequest(
        @NotNull UUID operationId,
        @NotNull UUID checkoutId,
        @NotNull @PositiveOrZero Long expectedBalanceVersion
) {}
