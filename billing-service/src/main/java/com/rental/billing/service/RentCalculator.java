package com.rental.billing.service;

import com.rental.billing.dto.ContractBillingContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.temporal.ChronoUnit;

public final class RentCalculator {
    private RentCalculator() {}

    public record RentCharge(long fullPeriodDays, long billableDays, long amountVnd) {}

    public static RentCharge calculate(ContractBillingContext context) {
        validate(context);

        long fullPeriodDays = ChronoUnit.DAYS.between(context.periodStart(), context.periodEndExclusive());
        long billableDays = ChronoUnit.DAYS.between(context.periodStart(), context.billableUntilExclusive());
        // Multiply before dividing so VND is rounded only once, after proration.
        long amount = BigDecimal.valueOf(context.rentAmount())
                .multiply(BigDecimal.valueOf(billableDays))
                .divide(BigDecimal.valueOf(fullPeriodDays), 0, RoundingMode.HALF_UP)
                .longValueExact();
        return new RentCharge(fullPeriodDays, billableDays, amount);
    }

    static void validate(ContractBillingContext context) {
        validateTerms(context);
        validateCertification(context);
    }

    private static void validateTerms(ContractBillingContext context) {
        if (context == null || context.startDate() == null || context.endDate() == null
                || context.periodStart() == null || context.periodEndExclusive() == null
                || context.billableUntilExclusive() == null || context.periodNumber() == null
                || context.periodNumber() < 1 || context.periodNumber() > 1200
                || context.termsVersion() == null || context.termsVersion() < 1
                || context.rentAmount() == null || context.rentAmount() < 0
                || !context.startDate().isBefore(context.endDate())
                || context.periodStart().isBefore(context.startDate())
                || !context.periodStart().isBefore(context.billableUntilExclusive())
                || context.billableUntilExclusive().isAfter(context.periodEndExclusive())
                || context.billableUntilExclusive().isAfter(context.endDate())) {
            throw new IllegalArgumentException("Invalid Rental billing period or rent terms");
        }
    }

    private static void validateCertification(ContractBillingContext context) {
        // Rental only returns a successful context for certified occupancy. The fingerprint
        // identifies that snapshot and is not a substitute for obtaining it from Rental.
        if (context.contextFingerprint() == null || !context.contextFingerprint().matches("sha256:[a-f0-9]{64}")
                || context.occupants() == null || context.occupants().isEmpty()) {
            throw new IllegalArgumentException("Certified Rental occupancy context is required");
        }
        for (var occupant : context.occupants()) {
            if (occupant == null || occupant.occupantId() == null || occupant.occupiedFrom() == null
                    || occupant.occupiedToExclusive() == null
                    || !occupant.occupiedFrom().isBefore(occupant.occupiedToExclusive())
                    || occupant.occupiedFrom().isBefore(context.periodStart())
                    || occupant.occupiedToExclusive().isAfter(context.billableUntilExclusive())) {
                throw new IllegalArgumentException("Invalid certified occupancy interval");
            }
        }
    }
}
