package com.rental.rental.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

import java.time.LocalDate;

public record UpdateDraftContractRequest(
        @NotNull Long expectedVersion,
        @NotNull LocalDate startDate,
        @NotNull LocalDate endDate,
        @NotNull @PositiveOrZero Long rentAmount,
        @NotNull @PositiveOrZero Long depositRequired
) {
}
