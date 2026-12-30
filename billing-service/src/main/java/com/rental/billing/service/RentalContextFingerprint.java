package com.rental.billing.service;

import com.rental.billing.dto.ContractBillingContext;
import com.rental.billing.dto.ContractBillingContext.OccupancyInterval;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;

final class RentalContextFingerprint {
    private RentalContextFingerprint() {}

    // Canonical billing-context-v1 encoding from Rental checkpoint 24ad3d6.
    static String compute(ContractBillingContext context) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }

        add(digest, "billing-context-v1", context.contractId(), context.propertyId(), context.roomId(),
                context.tenantUserId(), context.contractStatus(), context.startDate(), context.endDate(),
                context.periodNumber(), context.periodStart(), context.periodEndExclusive(),
                context.billableUntilExclusive(), context.rentAmount(), context.termsVersion(),
                context.occupants().size());
        context.occupants().stream().sorted(Comparator
                .comparing((OccupancyInterval interval) -> interval.occupantId().toString())
                .thenComparing(OccupancyInterval::occupiedFrom)
                .thenComparing(OccupancyInterval::occupiedToExclusive))
                .forEach(interval -> add(digest, interval.occupantId(), interval.occupiedFrom(),
                        interval.occupiedToExclusive()));
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }

    private static void add(MessageDigest digest, Object... values) {
        for (Object value : values) {
            byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
            digest.update(bytes);
        }
    }
}
