package com.rental.property.service;

import com.rental.property.dto.PricingContract;
import com.rental.property.entity.PricingPolicy;
import com.rental.property.entity.Property;
import com.rental.property.repository.PricingPolicyRepository;
import com.rental.property.repository.PropertyRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

@Service
public class PricingPolicyService {
    private static final PricingContract.Item DEFAULT_INTERNET_WASTE =
            new PricingContract.Item("INTERNET_WASTE", "SERVICE_FEE", "Internet and waste",
                    "PERSON_MONTH", 50_000L);
    private final PropertyRepository properties;
    private final PricingPolicyRepository policies;
    private final PricingChangeOutbox outbox;
    public PricingPolicyService(PropertyRepository properties, PricingPolicyRepository policies, PricingChangeOutbox outbox) {
        this.properties = properties;
        this.policies = policies;
        this.outbox = outbox;
    }

    @Transactional(readOnly = true)
    public PricingContract.Response read(UUID propertyId, LocalDate from, LocalDate to) {
        if (from == null || to == null || !from.isBefore(to)) throw bad("from must be before to");
        if (!properties.existsById(propertyId)) throw missing();
        return new PricingContract.Response(propertyId, "VND",
                policies.findOverlapping(propertyId, from, to).stream().map(PricingPolicy::toDto).toList());
    }

    /** Serialize writes per property, including the first version. Never rewrite old item prices. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PricingContract.Policy publish(UUID propertyId, UUID actor, PricingContract.Update request) {
        if (request == null || request.effectiveFrom() == null) throw bad("effectiveFrom is required");
        LocalDate start = request.effectiveFrom();
        if (start.getYear() < 1000 || start.getYear() > 9999)
            throw bad("effectiveFrom year must be between 1000 and 9999");
        List<PricingContract.Item> items = normalize(request.items());
        String reason = normalizeReason(request.changeReason());
        Property property = properties.findByIdForUpdate(propertyId).orElseThrow(PricingPolicyService::missing);
        var last = policies.findFirstByProperty_IdOrderByEffectiveFromDesc(propertyId).orElse(null);
        int version = 1;
        if (last != null) {
            var previous = last.toDto();
            if (start.equals(last.getEffectiveFrom()) && Objects.equals(reason, previous.changeReason())) {
                // Check exact historical replay first; never add a default to stored legacy data.
                if (items.equals(previous.items())) return previous;
                // A retry of first setup may omit the fee that the server defaulted.
                if (last.getVersion() == 1 && items.size() < 100
                        && withInitialDefault(items).equals(previous.items())) return previous;
            }
            if (!start.isAfter(last.getEffectiveFrom())) throw conflict("Pricing period overlaps an existing version");
            if (!start.isAfter(LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"))))
                throw conflict("New versions must start on a future date");
            if (reason == null) throw bad("changeReason is required for a new version");
            if (last.getEffectiveTo() != null) throw conflict("Latest policy is not open-ended");
            version = Math.addExact(last.getVersion(), 1);
        }
        if (last == null) items = withInitialDefault(items);
        validateNewFees(items);
        var previous = last == null ? null : last.toDto();
        if (last != null) last.closeAt(start);
        var saved = policies.saveAndFlush(new PricingPolicy(property, version, start, actor, items, reason)).toDto();
        if (previous != null && !financialTerms(previous.items()).equals(financialTerms(saved.items()))) {
            outbox.enqueue(propertyId, previous, saved);
        }
        return saved;
    }

    // Descriptions alone do not change a charge. Additions, removals and changes
    // to the type, unit or rate do affect the pricing configuration.
    private record FinancialTerm(String lineType, String unit, Long unitPrice) {}

    private static Map<String, FinancialTerm> financialTerms(List<PricingContract.Item> items) {
        Map<String, FinancialTerm> result = new HashMap<>();
        for (var item : items) {
            result.put(item.chargeCode(), new FinancialTerm(item.lineType(), item.unit(), item.unitPrice()));
        }
        return result;
    }

    private static List<PricingContract.Item> normalize(List<PricingContract.ItemInput> inputs) {
        if (inputs == null || inputs.isEmpty() || inputs.size() > 100) throw bad("items must contain 1 to 100 charges");
        Map<String, PricingContract.Item> items = new TreeMap<>();
        for (var input : inputs) {
            if (input == null || input.chargeCode() == null || input.lineType() == null
                    || input.unit() == null || input.description() == null || input.unitPrice() == null)
                throw bad("All item fields are required");
            String code = input.chargeCode().trim();
            String desc = input.description().trim();
            if (!code.matches("[A-Z][A-Z0-9_]{0,63}") || desc.isEmpty() || desc.length() > 255)
                throw bad("Invalid chargeCode or description");
            boolean valid = switch (input.lineType()) {
                case "ELECTRICITY" -> code.equals("ELECTRICITY") && input.unit().equals("KWH");
                case "WATER" -> code.equals("WATER") && input.unit().equals("M3");
                case "SERVICE_FEE", "OTHER" -> !Set.of("ELECTRICITY", "WATER", "RENT").contains(code)
                        && Set.of("ROOM_MONTH", "PERSON_MONTH").contains(input.unit());
                default -> false;
            };
            if (!valid) throw bad("Invalid lineType, chargeCode or unit combination");
            long amount;
            try { amount = input.unitPrice().longValueExact(); }
            catch (ArithmeticException ex) { throw bad("unitPrice must be an integer VND amount in Long range"); }
            if (amount < 0) throw bad("unitPrice cannot be negative");
            var item = new PricingContract.Item(code, input.lineType(), desc, input.unit(), amount);
            if (items.putIfAbsent(code, item) != null) throw bad("Duplicate chargeCode: " + code);
        }
        return List.copyOf(items.values());
    }

    private static List<PricingContract.Item> withInitialDefault(List<PricingContract.Item> items) {
        if (items.stream().anyMatch(item -> "INTERNET_WASTE".equals(item.chargeCode()))) return items;
        if (items.size() >= 100) throw bad("Initial policy must leave room for the default INTERNET_WASTE charge");
        var result = new ArrayList<>(items);
        result.add(DEFAULT_INTERNET_WASTE);
        result.sort(Comparator.comparing(PricingContract.Item::chargeCode));
        return List.copyOf(result);
    }

    private static String normalizeReason(String input) {
        if (input == null || input.isBlank()) return null;
        String reason = input.trim();
        if (reason.length() > 500) throw bad("changeReason must not exceed 500 characters");
        return reason;
    }

    /** Apply new fee rules only to new versions, not historical reads or exact replays. */
    private static void validateNewFees(List<PricingContract.Item> items) {
        for (var item : items) {
            switch (item.chargeCode()) {
                case "INTERNET", "WASTE" -> throw bad("Use INTERNET_WASTE instead of separate INTERNET or WASTE charges");
                case "INTERNET_WASTE" -> {
                    if (!"SERVICE_FEE".equals(item.lineType()) || !"PERSON_MONTH".equals(item.unit()))
                        throw bad("INTERNET_WASTE requires SERVICE_FEE and PERSON_MONTH");
                }
                case "PARKING" -> {
                    if (item.unitPrice() != 0L) throw bad("PARKING must be free");
                }
                default -> { }
            }
        }
    }

    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "Property not found"); }
}
