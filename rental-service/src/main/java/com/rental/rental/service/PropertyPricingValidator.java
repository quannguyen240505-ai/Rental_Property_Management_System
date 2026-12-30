package com.rental.rental.service;
import com.rental.rental.dto.PropertyPricingResponse;
import com.rental.rental.dto.PropertyPricingResponse.Policy;
import com.rental.rental.dto.PropertyPricingResponse.Item;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
public final class PropertyPricingValidator {
    private PropertyPricingValidator() {}
    public static Policy select(
            PropertyPricingResponse response,
            UUID propertyId,
            LocalDate date,
            List<String> applicableFees
    ) {
        final List<String> fees;
        try {
            fees = ApplicableFeesCanonicalizer
                    .canonicalize(applicableFees);
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_APPLICABLE_FEES");
        }
        if (propertyId == null || date == null
                || response == null
                || !propertyId.equals(response.propertyId())
                || !"VND".equals(response.currency())
                || response.policies() == null) {
            throw unavailable();
        }
        for (Policy policy : response.policies()) {
            validatePolicy(policy);
        }
        List<Policy> matching = response.policies()
                .stream()
                .filter(policy ->
                        !date.isBefore(policy.effectiveFrom())
                        && (policy.effectiveTo() == null
                        || date.isBefore(policy.effectiveTo())))
                .toList();
        if (matching.size() != 1) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "PRICING_COVERAGE_UNRESOLVED");
        }
        Policy policy = matching.getFirst();
        Map<String, Item> items = new HashMap<>();
        for (Item item : policy.items()) {
            items.put(item.chargeCode(), item);
        }
        List<Item> selected = fees.stream()
                .map(code -> {
                    Item item = items.get(code);
                    if (item == null) {
                        throw new ResponseStatusException(
                                HttpStatus.CONFLICT,
                                "APPLICABLE_FEE_NOT_CONFIGURED");
                    }
                    return item;
                })
                .toList();
        return new Policy(
                policy.policyId(),
                policy.version(),
                policy.effectiveFrom(),
                policy.effectiveTo(),
                selected,
                policy.changeReason()
        );
    }
    private static void validatePolicy(Policy policy) {
        if (policy == null
                || policy.policyId() == null
                || policy.version() == null
                || policy.version() < 1
                || policy.effectiveFrom() == null
                || policy.items() == null
                || policy.items().isEmpty()
                || (policy.effectiveTo() != null
                    && !policy.effectiveTo()
                        .isAfter(policy.effectiveFrom()))) {
            throw unavailable();
        }
        try {
            ApplicableFeesCanonicalizer.canonicalize(
                    policy.items().stream()
                            .map(item -> item == null
                                    ? null : item.chargeCode())
                            .toList()
            );
        } catch (IllegalArgumentException ex) {
            throw unavailable();
        }
        for (Item item : policy.items()) {
            if (item == null
                    || item.description() == null
                    || item.description().isBlank()
                    || item.unitPrice() == null
                    || item.unitPrice() < 0
                    || !validUnit(item)) {
                throw unavailable();
            }
        }
    }
    private static boolean validUnit(Item item) {
        if (item.lineType() == null || item.unit() == null) {
            return false;
        }
        return switch (item.lineType()) {
            case "ELECTRICITY" -> "KWH".equals(item.unit());
            case "WATER" -> "M3".equals(item.unit());
            case "SERVICE_FEE", "OTHER" ->
                    "ROOM_MONTH".equals(item.unit())
                    || "PERSON_MONTH".equals(item.unit());
            default -> false;
        };
    }
    public static void requireUnchanged(
            Policy current,
            UUID expectedPolicyId,
            Integer expectedVersion
    ) {
        if (current == null
                || expectedPolicyId == null
                || expectedVersion == null
                || !expectedPolicyId.equals(current.policyId())
                || !expectedVersion.equals(current.version())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "PRICING_PREVIEW_CHANGED");
        }
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "INVALID_PROPERTY_PRICING_RESPONSE");
    }
}
