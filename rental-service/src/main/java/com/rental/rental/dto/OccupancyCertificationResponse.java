
package com.rental.rental.dto;

import java.time.LocalDate;
import java.util.UUID;

public record OccupancyCertificationResponse(
        UUID contractId,
        Integer periodNumber,
        LocalDate periodStart,
        LocalDate periodEndExclusive,
        Boolean occupancyCertified
) {
}
