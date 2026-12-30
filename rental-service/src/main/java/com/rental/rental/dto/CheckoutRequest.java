package com.rental.rental.dto;

import jakarta.validation.constraints.NotNull;
import java.time.LocalDate;

public record CheckoutRequest(
        @NotNull LocalDate checkoutDate,
        String notes,
        @NotNull Boolean usedRoomOnCheckoutDate
) {}
