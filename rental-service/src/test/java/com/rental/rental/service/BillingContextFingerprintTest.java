
package com.rental.rental.service;

import com.rental.rental.dto.ContractBillingContextResponse;
import com.rental.rental.dto.ContractBillingContextResponse.OccupancyInterval;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BillingContextFingerprintTest {

    private final UUID contractId =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private final UUID propertyId =
            UUID.fromString("00000000-0000-0000-0000-000000000002");

    private final UUID roomId =
            UUID.fromString("00000000-0000-0000-0000-000000000003");

    private final UUID tenantId =
            UUID.fromString("00000000-0000-0000-0000-000000000004");

    private final UUID roommateId =
            UUID.fromString("00000000-0000-0000-0000-000000000005");

    private ContractBillingContextResponse context(
            long rent,
            List<OccupancyInterval> occupants) {

        return new ContractBillingContextResponse(
                contractId,
                propertyId,
                roomId,
                tenantId,
                "ACTIVE",
                LocalDate.of(2026, 1, 15),
                LocalDate.of(2027, 1, 15),
                1,
                LocalDate.of(2026, 1, 15),
                LocalDate.of(2026, 2, 15),
                LocalDate.of(2026, 2, 15),
                rent,
                1,
                occupants,
                null
        );
    }

    private OccupancyInterval primary() {
        return new OccupancyInterval(
                tenantId,
                LocalDate.of(2026, 1, 15),
                LocalDate.of(2026, 2, 15)
        );
    }

    private OccupancyInterval roommate() {
        return new OccupancyInterval(
                roommateId,
                LocalDate.of(2026, 1, 20),
                LocalDate.of(2026, 2, 10)
        );
    }

    @Test
    void identicalDataProducesSameFingerprint() {
        var value = context(
                2_000_000L,
                List.of(primary(), roommate())
        );

        String first =
                BillingContextFingerprint.compute(value);
        String second =
                BillingContextFingerprint.compute(value);

        assertEquals(first, second);
        assertTrue(first.matches("sha256:[0-9a-f]{64}"));
    }

    @Test
    void occupantOrderDoesNotChangeFingerprint() {
        var first = context(
                2_000_000L,
                List.of(primary(), roommate())
        );

        var second = context(
                2_000_000L,
                List.of(roommate(), primary())
        );

        assertEquals(
                BillingContextFingerprint.compute(first),
                BillingContextFingerprint.compute(second)
        );
    }

    @Test
    void rentChangeChangesFingerprint() {
        var first = context(
                2_000_000L,
                List.of(primary())
        );

        var second = context(
                2_500_000L,
                List.of(primary())
        );

        assertNotEquals(
                BillingContextFingerprint.compute(first),
                BillingContextFingerprint.compute(second)
        );
    }

    @Test
    void occupancyChangeChangesFingerprint() {
        var first = context(
                2_000_000L,
                List.of(primary())
        );

        var second = context(
                2_000_000L,
                List.of(primary(), roommate())
        );

        assertNotEquals(
                BillingContextFingerprint.compute(first),
                BillingContextFingerprint.compute(second)
        );
    }
}
