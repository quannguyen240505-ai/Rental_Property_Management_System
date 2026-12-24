
package com.rental.billing.service;

import static com.rental.billing.service.RentalMeterService.boundary;
import static com.rental.billing.service.RentalMeterService.conflict;

import com.rental.billing.dto.ContractBillingContext;
import com.rental.billing.dto.RentalMeter.Meter;
import com.rental.billing.dto.RentalMeter.Reading;
import com.rental.billing.dto.RentalMeter.Status;
import com.rental.billing.entity.UtilityType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;

@Service
class RentalUtilityCharges {
    record Segment(Meter meter, Reading opening, Reading closing, BigDecimal openingIndex, BigDecimal closingIndex,
            BigDecimal quantity) {}

    record Charge(PropertyPricingClient.Item item, List<Segment> segments, BigDecimal quantity, long amount) {}

    private final RentalMeterService meters;
    private final MeterEvidenceService evidence;

    RentalUtilityCharges(RentalMeterService meters, MeterEvidenceService evidence) {
        this.meters = meters;
        this.evidence = evidence;
    }

    List<Charge> calculate(ContractBillingContext context, PropertyPricingClient.Policy policy) {
        var applicableFees = ApplicableFeeSet.requireConfirmed(context);
        if (applicableFees.stream().noneMatch(ApplicableFeeSet::isMeterUtility)) {
            return List.of();
        }
        Instant start = boundary(context.periodStart());
        Instant end = boundary(context.billableUntilExclusive());
        if (!start.isBefore(end) || end.isAfter(Instant.now())) {
            throw conflict("RENTAL_METER_PERIOD_NOT_CLOSED");
        }

        var readings = meters.currentBetween(context.roomId(), context.propertyId(), start, end);
        var charges = new ArrayList<Charge>();
        for (var type : UtilityType.values()) {
            if (!applicableFees.contains(type.name())) {
                continue;
            }
            String unit = type == UtilityType.ELECTRICITY ? "KWH" : "M3";
            var price = policy.items().stream().filter(item -> type.name().equals(item.chargeCode())
                    && type.name().equals(item.lineType()) && unit.equals(item.unit())).findFirst()
                    .orElseThrow(() -> conflict("REQUIRED_UTILITY_PRICE_MISSING_" + type));
            var history = meters.meters(context.roomId(), context.propertyId(), type);
            var segments = segments(history, readings, start, end, type);
            BigDecimal quantity = segments.stream().map(Segment::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
            try {
                long amount = quantity.multiply(BigDecimal.valueOf(price.unitPrice()))
                        .setScale(0, RoundingMode.HALF_UP).longValueExact();
                if (quantity.precision() > 12) {
                    throw conflict("RENTAL_DRAFT_AMOUNT_OUT_OF_RANGE");
                }
                charges.add(new Charge(price, segments, quantity, amount));
            } catch (ArithmeticException ex) {
                throw conflict("RENTAL_DRAFT_AMOUNT_OUT_OF_RANGE");
            }
        }
        return List.copyOf(charges);
    }

    private List<Segment> segments(List<Meter> history, List<Reading> readings, Instant start, Instant end,
            UtilityType type) {
        if (history.isEmpty() || history.getFirst().installedAt().isAfter(start)) {
            throw conflict("METER_COVERAGE_MISSING_" + type);
        }
        var segments = new ArrayList<Segment>();
        for (int i = 0; i < history.size(); i++) {
            var meter = history.get(i);
            var next = i + 1 < history.size() ? history.get(i + 1) : null;
            if (!meter.installedAt().isBefore(end)) {
                break;
            }
            if (next != null && !next.installedAt().isAfter(start)) {
                continue;
            }

            boolean startsAtReplacement = i > 0 && !meter.installedAt().isBefore(start);
            var opening = startsAtReplacement
                    ? verified(readings, reading -> meter.id().equals(reading.replacementMeterId())
                            && meter.installedAt().equals(reading.measuredAt()), type)
                    : verified(readings, reading -> meter.id().equals(reading.meterId())
                            && start.equals(reading.measuredAt()) && reading.replacementMeterId() == null, type);

            boolean endsAtReplacement = next != null && !next.installedAt().isAfter(end);
            var closing = endsAtReplacement
                    ? verified(readings, reading -> next.id().equals(reading.replacementMeterId())
                            && meter.id().equals(reading.meterId()) && next.installedAt().equals(reading.measuredAt()), type)
                    : verified(readings, reading -> meter.id().equals(reading.meterId())
                            && end.equals(reading.measuredAt()) && reading.replacementMeterId() == null, type);

            BigDecimal openingIndex = startsAtReplacement ? opening.replacementInitialValue() : opening.value();
            BigDecimal closingIndex = closing.value();
            BigDecimal quantity = closingIndex.subtract(openingIndex);
            if (quantity.signum() < 0) {
                throw conflict("METER_INDEX_DECREASED_" + type);
            }
            segments.add(new Segment(meter, opening, closing, openingIndex, closingIndex, quantity));
        }
        return List.copyOf(segments);
    }

    private Reading verified(List<Reading> readings, Predicate<Reading> matches, UtilityType type) {
        var candidates = readings.stream().filter(matches).toList();
        if (candidates.size() != 1 || candidates.getFirst().status() != Status.VERIFIED) {
            throw conflict("VERIFIED_METER_BOUNDARY_REQUIRED_" + type);
        }
        Reading reading = candidates.getFirst();
        evidence.requireStored(reading.evidenceUrl());
        return reading;
    }
}
