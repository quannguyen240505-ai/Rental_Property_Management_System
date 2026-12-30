package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;

import com.rental.billing.service.SettlementAmounts;
import org.junit.jupiter.api.Test;

class SettlementAmountsTest {
    @Test
    void returnsOnlyTheApplicableProjectedAmount() {
        assertEquals(new SettlementAmounts(600, 0), SettlementAmounts.estimate(300, 100, 1000));
        assertEquals(new SettlementAmounts(0, 100), SettlementAmounts.estimate(900, 200, 1000));
        assertEquals(new SettlementAmounts(0, 0), SettlementAmounts.estimate(900, 100, 1000));
        assertEquals(new SettlementAmounts(0, 300), SettlementAmounts.estimate(300, 0, 0));
    }

    @Test
    void rejectsInvalidAndUnrepresentableAmounts() {
        assertThrows(IllegalArgumentException.class, () -> SettlementAmounts.estimate(-1, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> SettlementAmounts.estimate(0, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> SettlementAmounts.estimate(0, 0, -1));
        assertThrows(ArithmeticException.class, () -> SettlementAmounts.estimate(Long.MAX_VALUE, 1, 0));
        assertEquals(new SettlementAmounts(0, Long.MAX_VALUE),
                SettlementAmounts.estimate(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE));
    }
}
