package com.rental.billing.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.rental.billing.dto.ContractBillingContext;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;

class RentalUtilityChargesTest {
    private final RentalMeterService meters = mock(RentalMeterService.class);
    private final MeterEvidenceService evidence = mock(MeterEvidenceService.class);
    private final RentalUtilityCharges charges = new RentalUtilityCharges(meters, evidence);
    private final PropertyPricingClient.Policy noPrices =
            new PropertyPricingClient.Policy(UUID.randomUUID(), 1, LocalDate.of(2026, 1, 1), null, List.of());

    @Test
    void confirmedEmptyOrNonUtilityFeesNeedNoMetersOrUtilityPrices() {
        for (var fees : List.of(List.<String>of(), List.of("CLEANING"))) {
            assertEquals(List.of(), charges.calculate(context(fees, "CONFIRMED", 1L,
                    ApplicableFeeSet.fingerprint(fees)), noPrices));
        }
        verifyNoInteractions(meters, evidence);
    }

    @Test
    void unspecifiedIsStillDifferentFromConfirmedEmpty() {
        assertEquals("APPLICABLE_FEES_UNSPECIFIED", assertThrows(ResponseStatusException.class,
                () -> charges.calculate(context(null, "UNSPECIFIED", 0L, null), noPrices)).getReason());
        verifyNoInteractions(meters, evidence);
    }

    @Test
    void absentOrInvalidMetadataCannotBecomeAnEmptyFeeSet() {
        for (var invalid : List.of(context(null, null, null, null),
                context(List.of(), "CONFIRMED", 0L, ApplicableFeeSet.fingerprint(List.of())),
                context(List.of("ELECTRICITY"), "CONFIRMED", 1L, ApplicableFeeSet.fingerprint(List.of())))) {
            assertEquals("INVALID_APPLICABLE_FEES_CONTEXT", assertThrows(ResponseStatusException.class,
                    () -> charges.calculate(invalid, noPrices)).getReason());
        }
        verifyNoInteractions(meters, evidence);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ELECTRICITY", "WATER"})
    void contractedUtilityStillRequiresItsMatchingPrice(String code) {
        var fees = List.of(code);
        assertEquals("REQUIRED_UTILITY_PRICE_MISSING_" + code, assertThrows(ResponseStatusException.class,
                () -> charges.calculate(context(fees, "CONFIRMED", 1L,
                        ApplicableFeeSet.fingerprint(fees)), noPrices)).getReason());
    }

    private ContractBillingContext context(List<String> fees, String status, Long version, String fingerprint) {
        var start = LocalDate.of(2026, 2, 1);
        var end = LocalDate.of(2026, 3, 1);
        return new ContractBillingContext(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                "ACTIVE", start, null, 1, start, end, end, 3100000L, 1, List.of(), "context",
                fees, status, version, fingerprint);
    }
}
