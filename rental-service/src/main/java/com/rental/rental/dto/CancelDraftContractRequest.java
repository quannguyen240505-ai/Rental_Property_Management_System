package com.rental.rental.dto;

import jakarta.validation.constraints.NotNull;

public record CancelDraftContractRequest(
        @NotNull Long expectedVersion
) {
}
