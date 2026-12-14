package com.rental.rental.dto;
import java.util.UUID;
public record DepositReleaseRequest(
        UUID operationId,
        UUID checkoutId,
        Long expectedBalanceVersion
) {}
