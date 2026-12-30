package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;

import com.rental.billing.dto.ContractBillingContext;
import com.rental.billing.dto.ContractBillingContext.OccupancyInterval;
import com.rental.billing.service.RentCalculator;
import com.rental.billing.service.RentCalculator.RentCharge;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.json.JsonMapper;

class RentCalculatorTest {
    private static final String FINGERPRINT = "sha256:" + "a".repeat(64);
    private static final UUID OCCUPANT = UUID.fromString("11111111-1111-4111-8111-111111111111");

    @ParameterizedTest
    @CsvSource({
        "2026-04-01, 2026-05-01, 2026-05-01, 3000000, 30, 30, 3000000",
        "2026-04-01, 2026-05-01, 2026-04-16, 3000000, 30, 15, 1500000",
        "2027-02-01, 2027-03-01, 2027-02-15, 2800000, 28, 14, 1400000",
        "2028-02-01, 2028-03-01, 2028-02-15, 2900000, 29, 14, 1400000",
        "2028-02-29, 2028-03-31, 2028-03-15, 3100000, 31, 15, 1500000",
        "2026-01-31, 2026-02-28, 2026-02-28, 2800000, 28, 28, 2800000",
        "2026-04-01, 2026-05-01, 2026-04-16, 1000001, 30, 15, 500001",
        "2026-04-01, 2026-05-01, 2026-04-15, 1000001, 30, 14, 466667",
        "2026-04-01, 2026-05-01, 2026-04-16, 9223372036854775807, 30, 15, 4611686018427387904",
        "2026-04-01, 2026-05-01, 2026-04-16, 0, 30, 15, 0"
    })
    void usesRentalBoundariesAndRoundsEachRentCharge(LocalDate start, LocalDate end, LocalDate actualEnd,
            long rent, long fullDays, long billableDays, long amount) {
        var context = context(start, end, actualEnd, rent);
        assertEquals(new RentCharge(fullDays, billableDays, amount), RentCalculator.calculate(context));
    }

    @Test
    void readsFieldsFromTheRentalWireContract() {
        var context = JsonMapper.builder().build().readValue("""
                {
                  "contractId":"22222222-2222-4222-8222-222222222222", "contractStatus":"ACTIVE",
                  "startDate":"2026-01-31", "endDate":"2026-03-15", "periodNumber":2,
                  "periodStart":"2026-02-28", "periodEndExclusive":"2026-03-31",
                  "billableUntilExclusive":"2026-03-15", "rentAmount":3100000, "termsVersion":1,
                  "occupants":[{"occupantId":"11111111-1111-4111-8111-111111111111",
                                "occupiedFrom":"2026-02-28","occupiedToExclusive":"2026-03-15"}],
                  "contextFingerprint":"%s"
                }
                """.formatted(FINGERPRINT), ContractBillingContext.class);
        assertEquals(new RentCharge(31, 15, 1500000), RentCalculator.calculate(context));
    }

    @Test
    void rejectsInvalidPeriodAndMissingRentTerms() {
        var start = LocalDate.of(2026, 4, 1);
        var end = LocalDate.of(2026, 5, 1);
        assertThrows(IllegalArgumentException.class, () -> RentCalculator.calculate(null));
        for (var invalid : List.of(
                context(start, start, start, 1000L),
                context(start, end, start, 1000L),
                context(start, end, end.plusDays(1), 1000L),
                context(start, end, null, 1000L),
                context(start, end, end, null),
                context(start, end, end, -1L))) {
            assertThrows(IllegalArgumentException.class, () -> RentCalculator.calculate(invalid));
        }
    }

    @Test
    void requiresCertifiedOccupancyReturnedByRental() {
        var start = LocalDate.of(2026, 4, 1);
        var end = LocalDate.of(2026, 5, 1);
        var occupancy = List.of(new OccupancyInterval(OCCUPANT, start, end));
        var badOccupancy = List.of(new OccupancyInterval(OCCUPANT, start.minusDays(1), end));
        for (var invalid : List.of(
                new ContractBillingContext(null, null, null, null, null, start, end, 1, start, end, end, 1000L, 1, occupancy, null),
                new ContractBillingContext(null, null, null, null, null, start, end, 1, start, end, end, 1000L, 1, List.of(), FINGERPRINT),
                new ContractBillingContext(null, null, null, null, null, start, end, 1, start, end, end, 1000L, 1, badOccupancy, FINGERPRINT))) {
            assertThrows(IllegalArgumentException.class, () -> RentCalculator.calculate(invalid));
        }
    }

    private static ContractBillingContext context(LocalDate start, LocalDate end, LocalDate actualEnd, Long rent) {
        return new ContractBillingContext(null, null, null, null, null, start, actualEnd, 1, start, end, actualEnd, rent, 1,
                List.of(new OccupancyInterval(OCCUPANT, start, actualEnd)), FINGERPRINT);
    }
}
