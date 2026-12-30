
package com.rental.rental.dto;

import java.time.LocalDate;
import java.util.UUID;

public record BillingPeriodResponse(
        UUID contractId,
        Integer periodNumber,
        LocalDate periodStart,
        LocalDate periodEndExclusive,
        Long rentAmount,
        Integer termsVersion,
        Boolean occupancyCertified
) {
}
