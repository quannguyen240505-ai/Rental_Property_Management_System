package com.rental.billing.service;

import com.rental.billing.dto.ContractBillingContext;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

class ApplicableFeeSetTest {
    private static final String EMPTY = "4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945";
    private static final String TWO = "e4df12f89de21f63957d987fc0613465eb772345168824bedf43f0c14c04aefc";

    @Test
    void canonicalizesAndVerifiesCompactJsonFingerprint() {
        assertEquals(List.of(), ApplicableFeeSet.requireConfirmed(context(List.of(), "CONFIRMED", 1L, EMPTY)));
        assertEquals(List.of("INTERNET_WASTE", "PARKING"), ApplicableFeeSet.requireConfirmed(
                context(List.of("PARKING", "INTERNET_WASTE"), "CONFIRMED", 1L, TWO)));
        assertEquals(List.of("INTERNET_WASTE", "PARKING"), ApplicableFeeSet.requireConfirmed(
                context(List.of("PARKING", "INTERNET_WASTE"), "CONFIRMED", 2L, TWO)));
    }

    @Test
    void enforcesRentalChargeCodeContract() {
        var valid = List.of("A", "A0_", "A" + "Z".repeat(63), "ELECTRICITY", "WATER");
        assertEquals(valid.stream().sorted().toList(), ApplicableFeeSet.canonicalize(valid));
        for (String invalid : List.of("", "1FEE", "_FEE", "parking", " PARKING", "PARKING ",
                "FEE-DAY", "FEE DAY", "A" + "Z".repeat(64))) {
            assertEquals("INVALID_APPLICABLE_FEES_CONTEXT", assertThrows(ResponseStatusException.class,
                    () -> ApplicableFeeSet.canonicalize(List.of(invalid))).getReason());
        }
        assertThrows(ResponseStatusException.class,
                () -> ApplicableFeeSet.canonicalize(java.util.Arrays.asList((String) null)));
        assertThrows(ResponseStatusException.class,
                () -> ApplicableFeeSet.canonicalize(List.of("PARKING", "PARKING")));
        var hundred = java.util.stream.IntStream.range(0, 100).mapToObj(i -> "FEE_" + i).toList();
        assertEquals(100, ApplicableFeeSet.canonicalize(hundred).size());
        assertThrows(ResponseStatusException.class, () -> ApplicableFeeSet.canonicalize(
                java.util.stream.IntStream.range(0, 101).mapToObj(i -> "FEE_" + i).toList()));
    }

    @Test
    void validatesStatusVersionAndFingerprint() {
        var unspecified = context(null, "UNSPECIFIED", 0L, null);
        assertNull(ApplicableFeeSet.validate(unspecified));
        assertEquals("APPLICABLE_FEES_UNSPECIFIED", assertThrows(ResponseStatusException.class,
                () -> ApplicableFeeSet.requireConfirmed(unspecified)).getReason());
        for (var invalid : List.of(
                context(null, "CONFIRMED", 1L, EMPTY),
                context(List.of(), "CONFIRMED", 0L, EMPTY),
                context(List.of(), "CONFIRMED", null, EMPTY),
                context(List.of(), "CONFIRMED", 1L, TWO),
                context(List.of(), "CONFIRMED", 1L, EMPTY.toUpperCase()),
                context(List.of(), "UNSPECIFIED", 0L, null),
                context(null, "UNSPECIFIED", 1L, null),
                context(null, "UNSPECIFIED", 0L, EMPTY),
                context(null, null, null, null))) {
            assertEquals("INVALID_APPLICABLE_FEES_CONTEXT", assertThrows(ResponseStatusException.class,
                    () -> ApplicableFeeSet.validate(invalid)).getReason());
        }
    }

    private ContractBillingContext context(List<String> fees, String status, Long version, String fingerprint) {
        return new ContractBillingContext(null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, fees, status, version, fingerprint);
    }
}
