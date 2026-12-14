package com.rental.rental.dto;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;
public record CheckoutContextResponse(
        UUID checkoutId,
        UUID contractId,
        UUID roomId,
        UUID propertyId,
        UUID tenantUserId,
        LocalDate checkoutDate,
        Boolean usedRoomOnCheckoutDate,
        String contractStatus,
        LocalDateTime handoverConfirmedAt
) {}
