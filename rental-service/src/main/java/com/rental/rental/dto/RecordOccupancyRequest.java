
package com.rental.rental.dto;

import java.time.LocalDate;
import java.util.UUID;

public record RecordOccupancyRequest(
        UUID occupantId,
        Boolean primary,
        LocalDate occupiedFrom,
        LocalDate occupiedToExclusive
) {
}
