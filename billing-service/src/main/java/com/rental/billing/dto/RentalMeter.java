
package com.rental.billing.dto;

import com.rental.billing.entity.UtilityType;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class RentalMeter {
    private RentalMeter() {}

    public record Meter(UUID id, UtilityType utilityType, String serialNumber, Instant installedAt) {}

    public record Register(@NotNull UUID propertyId, @NotNull UUID roomId, @NotNull UtilityType utilityType,
            @NotBlank @Size(max = 100) String serialNumber, @NotNull Instant installedAt) {}

    public record Measure(@NotNull UUID propertyId, @NotNull UUID roomId, @NotNull UUID meterId,
            @NotNull Instant measuredAt, @NotNull @DecimalMin("0") @Digits(integer = 9, fraction = 3) BigDecimal value,
            @Size(max = 100) String replacementSerialNumber,
            @DecimalMin("0") @Digits(integer = 9, fraction = 3) BigDecimal replacementInitialValue,
            UUID supersedesId, @Size(max = 500) String reason) {}

    public record Decision(@NotNull Action action, @Size(max = 500) String reason) {}

    public enum Action { VERIFY, DISPUTE }

    public enum Status { PENDING, VERIFIED, DISPUTED }

    public record Reading(UUID id, UUID meterId, UUID replacementMeterId, Instant measuredAt,
            Instant recordedAt, BigDecimal value, BigDecimal replacementInitialValue, String evidenceUrl,
            UUID recordedBy, int revision, UUID supersedesId, String reason, Status status,
            Instant verifiedAt, UUID verifiedBy, Instant disputedAt, UUID disputedBy, String disputeReason,
            boolean current) {}

    public record RoomMeters(List<Meter> meters, List<Reading> readings) {}
}
