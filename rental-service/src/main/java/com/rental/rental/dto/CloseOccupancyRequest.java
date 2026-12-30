
package com.rental.rental.dto;

import java.time.LocalDate;

public record CloseOccupancyRequest(
        LocalDate occupiedToExclusive
) {
}
