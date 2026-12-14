package com.rental.rental.dto;
import java.util.UUID;
public record DepositApplyRequest(
        UUID operationId,
        UUID checkoutId,
        Long expectedBalanceVersion
) {}
