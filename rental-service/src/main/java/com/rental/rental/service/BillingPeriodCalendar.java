package com.rental.rental.service;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Objects;

/**
 * Billing boundaries are anchored to the ORIGINAL contract start day.
 * Short months clamp to their last day; subsequent months restore the anchor.
 * Periods use [start, endExclusive) and numbering begins at 1.
 */
public final class BillingPeriodCalendar {
    private BillingPeriodCalendar() {}

    public static LocalDate boundary(LocalDate originalStart, long monthOffset) {
        Objects.requireNonNull(originalStart, "originalStart");
        if (monthOffset < 0) {
            throw new IllegalArgumentException("monthOffset must be non-negative");
        }
        YearMonth target = YearMonth.from(originalStart).plusMonths(monthOffset);
        return target.atDay(Math.min(originalStart.getDayOfMonth(), target.lengthOfMonth()));
    }
}
