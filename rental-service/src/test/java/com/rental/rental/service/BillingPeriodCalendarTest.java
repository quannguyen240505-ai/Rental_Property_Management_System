package com.rental.rental.service;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

class BillingPeriodCalendarTest {
    @Test
    void january31ClampsInFebruaryButRestoresMarch31() {
        LocalDate anchor = LocalDate.of(2027, 1, 31);
        assertEquals(LocalDate.of(2027, 1, 31), BillingPeriodCalendar.boundary(anchor, 0));
        assertEquals(LocalDate.of(2027, 2, 28), BillingPeriodCalendar.boundary(anchor, 1));
        assertEquals(LocalDate.of(2027, 3, 31), BillingPeriodCalendar.boundary(anchor, 2));
        assertEquals(LocalDate.of(2027, 4, 30), BillingPeriodCalendar.boundary(anchor, 3));
        assertEquals(LocalDate.of(2027, 5, 31), BillingPeriodCalendar.boundary(anchor, 4));
    }

    @Test
    void january30RestoresOriginalDayAfterShortMonth() {
        LocalDate anchor = LocalDate.of(2026, 1, 30);
        assertEquals(LocalDate.of(2026, 2, 28), BillingPeriodCalendar.boundary(anchor, 1));
        assertEquals(LocalDate.of(2026, 3, 30), BillingPeriodCalendar.boundary(anchor, 2));
    }

    @Test
    void january29UsesLeapFebruary29AndRestoresMarch29() {
        LocalDate anchor = LocalDate.of(2028, 1, 29);
        assertEquals(LocalDate.of(2028, 2, 29), BillingPeriodCalendar.boundary(anchor, 1));
        assertEquals(LocalDate.of(2028, 3, 29), BillingPeriodCalendar.boundary(anchor, 2));
    }

    @Test
    void leapDayAcrossYearsRestoresWhenLeapYearReturns() {
        LocalDate anchor = LocalDate.of(2028, 2, 29);
        assertEquals(LocalDate.of(2029, 2, 28), BillingPeriodCalendar.boundary(anchor, 12));
        assertEquals(LocalDate.of(2032, 2, 29), BillingPeriodCalendar.boundary(anchor, 48));
    }

    @Test
    void extensionUsesOriginalAnchorAndNeverRestartsNumbering() {
        LocalDate anchor = LocalDate.of(2026, 1, 31);
        assertEquals(LocalDate.of(2027, 1, 31), BillingPeriodCalendar.boundary(anchor, 12));
        assertEquals(LocalDate.of(2027, 2, 28), BillingPeriodCalendar.boundary(anchor, 13));
        assertEquals(LocalDate.of(2027, 3, 31), BillingPeriodCalendar.boundary(anchor, 14));
        assertThrows(IllegalArgumentException.class, () -> BillingPeriodCalendar.boundary(anchor, -1));
    }
}
