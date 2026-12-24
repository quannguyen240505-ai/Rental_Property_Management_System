package com.rental.rental.service;
import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
class ApplicableFeesCanonicalizerTest {
    @Test
    void missingSelectionIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ApplicableFeesCanonicalizer
                        .canonicalize(null));
    }
    @Test
    void explicitEmptySelectionIsValid() {
        assertEquals(List.of(),
                ApplicableFeesCanonicalizer
                        .canonicalize(List.of()));
        assertEquals("[]",
                ApplicableFeesCanonicalizer
                        .canonicalJson(List.of()));
    }
    @Test
    void selectionIsSorted() {
        assertEquals(
                List.of("ELECTRICITY", "WATER"),
                ApplicableFeesCanonicalizer.canonicalize(
                        List.of("WATER", "ELECTRICITY"))
        );
    }
    @Test
    void duplicateCodesAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ApplicableFeesCanonicalizer.canonicalize(
                        List.of("WATER", "WATER")));
    }
    @Test
    void nullCodeIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ApplicableFeesCanonicalizer.canonicalize(
                        Arrays.asList("WATER", null)));
    }
    @Test
    void malformedCodesAreRejected() {
        for (String code : List.of(
                "", "water", " WATER", "WATER ",
                "WATER-1", "WATER\"",
                "1WATER", "A".repeat(65))) {
            assertThrows(IllegalArgumentException.class,
                    () -> ApplicableFeesCanonicalizer
                            .canonicalize(List.of(code)));
        }
    }
    @Test
    void canonicalJsonHasStableOrdering() {
        assertEquals(
                "[\"ELECTRICITY\",\"WATER\"]",
                ApplicableFeesCanonicalizer.canonicalJson(
                        List.of("WATER", "ELECTRICITY"))
        );
    }
    @Test
    void fingerprintIsIndependentOfInputOrder() {
        assertEquals(
                ApplicableFeesCanonicalizer.fingerprint(
                        List.of("WATER", "ELECTRICITY")),
                ApplicableFeesCanonicalizer.fingerprint(
                        List.of("ELECTRICITY", "WATER"))
        );
    }
    @Test
    void fingerprintChangesWithSelection() {
        assertNotEquals(
                ApplicableFeesCanonicalizer.fingerprint(
                        List.of("WATER")),
                ApplicableFeesCanonicalizer.fingerprint(
                        List.of("ELECTRICITY"))
        );
    }
    @Test
    void emptySelectionHasKnownSha256() {
        assertEquals(
                "4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945",
                ApplicableFeesCanonicalizer.fingerprint(
                        List.of())
        );
    }
    @Test
    void fingerprintIsLowercaseHex() {
        assertTrue(
                ApplicableFeesCanonicalizer.fingerprint(
                        List.of("WATER"))
                        .matches("[0-9a-f]{64}")
        );
    }
    @Test
    void resultIsImmutable() {
        List<String> result =
                ApplicableFeesCanonicalizer.canonicalize(
                        List.of("WATER"));
        assertThrows(UnsupportedOperationException.class,
                () -> result.add("ELECTRICITY"));
    }
    @Test
    void excessiveSelectionIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ApplicableFeesCanonicalizer.canonicalize(
                        Collections.nCopies(101, "WATER")));
    }
}
