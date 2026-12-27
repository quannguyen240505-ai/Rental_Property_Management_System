package com.rental.rental.service;

import java.time.LocalDate;

final class CheckoutBillingCutoff {
    private CheckoutBillingCutoff() {}

    static LocalDate effectiveEnd(LocalDate checkoutDate, boolean usedRoomOnCheckoutDate, LocalDate contractEnd) {
        LocalDate rawEffectiveEnd = usedRoomOnCheckoutDate ? checkoutDate.plusDays(1) : checkoutDate;
        return rawEffectiveEnd.isAfter(contractEnd) ? contractEnd : rawEffectiveEnd;
    }
}
