
package com.rental.rental.service;

import com.rental.rental.dto.ContractBillingContextResponse;
import com.rental.rental.dto.ContractBillingContextResponse.OccupancyInterval;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

public final class BillingContextFingerprint {

    private BillingContextFingerprint() {}

    public static String compute(
            ContractBillingContextResponse context) {

        Objects.requireNonNull(context, "context");

        try {
            MessageDigest digest =
                    MessageDigest.getInstance("SHA-256");

            // Versioned canonical representation.
            // Each field is UTF-8 and length-prefixed.
            add(digest, "billing-context-v1");

            add(digest, context.contractId().toString());
            add(digest, context.propertyId().toString());
            add(digest, context.roomId().toString());
            add(digest, context.tenantUserId().toString());

            add(digest, context.contractStatus());
            add(digest, context.startDate().toString());
            add(digest, context.endDate().toString());

            add(digest, Integer.toString(
                    context.periodNumber()));

            add(digest, context.periodStart().toString());
            add(digest, context.periodEndExclusive().toString());
            add(digest, context.billableUntilExclusive().toString());

            add(digest, Long.toString(context.rentAmount()));
            add(digest, Integer.toString(context.termsVersion()));

            List<OccupancyInterval> occupants =
                    new ArrayList<>(context.occupants());

            // Database or JSON order must not change the hash.
            occupants.sort(
                    Comparator
                            .comparing(
                                    (OccupancyInterval x) ->
                                            x.occupantId().toString())
                            .thenComparing(
                                    OccupancyInterval::occupiedFrom)
                            .thenComparing(
                                    OccupancyInterval::occupiedToExclusive)
            );

            add(digest, Integer.toString(occupants.size()));

            for (OccupancyInterval occupant : occupants) {
                add(digest, occupant.occupantId().toString());
                add(digest, occupant.occupiedFrom().toString());
                add(digest, occupant.occupiedToExclusive().toString());
            }

            return "sha256:" +
                    HexFormat.of().formatHex(digest.digest());

        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(
                    "SHA-256 unavailable", ex);
        }
    }

    private static void add(
            MessageDigest digest,
            String value) {

        byte[] bytes = Objects.requireNonNull(value)
                .getBytes(StandardCharsets.UTF_8);

        digest.update(
                ByteBuffer.allocate(4)
                        .putInt(bytes.length)
                        .array()
        );

        digest.update(bytes);
    }
}
