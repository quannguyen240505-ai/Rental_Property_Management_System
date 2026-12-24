package com.rental.rental.service;
import com.rental.rental.dto.PropertyPricingResponse;
import com.rental.rental.dto.PropertyPricingResponse.Policy;
import com.rental.rental.dto.PropertyPricingResponse.Item;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
class PropertyPricingValidatorTest {
    private final UUID propertyId = UUID.randomUUID();
    private final UUID policyId = UUID.randomUUID();
    private final LocalDate date =
            LocalDate.of(2026, 12, 19);
    private final Item water = new Item(
            "WATER", "WATER",
            "Water", "M3", 15000L);
    private final Item parking = new Item(
            "PARKING", "SERVICE_FEE",
            "Parking", "ROOM_MONTH", 0L);
    private Policy policy(List<Item> items) {
        return new Policy(
                policyId, 1,
                date.minusDays(1),
                null, items, null);
    }
    private PropertyPricingResponse response(
            List<Policy> policies) {
        return new PropertyPricingResponse(
                propertyId, "VND", policies);
    }
    private Policy select(List<String> fees) {
        return PropertyPricingValidator.select(
                response(List.of(
                        policy(List.of(water, parking)))),
                propertyId, date, fees);
    }
    @Test
    void selectsOnlyApplicableFees() {
        assertEquals(List.of(water),
                select(List.of("WATER")).items());
    }
    @Test
    void zeroPriceIsValid() {
        assertEquals(0L,
                select(List.of("PARKING"))
                        .items().getFirst().unitPrice());
    }
    @Test
    void emptySelectionIsValid() {
        assertTrue(select(List.of()).items().isEmpty());
    }
    @Test
    void unknownFeeIsRejected() {
        var ex = assertThrows(
                ResponseStatusException.class,
                () -> select(List.of("UNKNOWN")));
        assertEquals(409, ex.getStatusCode().value());
    }
    @Test
    void duplicateFeeIsRejected() {
        var ex = assertThrows(
                ResponseStatusException.class,
                () -> select(List.of("WATER", "WATER")));
        assertEquals(400, ex.getStatusCode().value());
    }
    @Test
    void missingCoverageIsRejected() {
        var ex = assertThrows(
                ResponseStatusException.class,
                () -> PropertyPricingValidator.select(
                        response(List.of()),
                        propertyId, date, List.of()));
        assertEquals(409, ex.getStatusCode().value());
    }
    @Test
    void ambiguousCoverageIsRejected() {
        var p = policy(List.of(water));
        var ex = assertThrows(
                ResponseStatusException.class,
                () -> PropertyPricingValidator.select(
                        response(List.of(p, p)),
                        propertyId, date, List.of("WATER")));
        assertEquals(409, ex.getStatusCode().value());
    }
    @Test
    void wrongPropertyIsRejected() {
        var ex = assertThrows(
                ResponseStatusException.class,
                () -> PropertyPricingValidator.select(
                        response(List.of(policy(List.of(water)))),
                        UUID.randomUUID(),
                        date, List.of("WATER")));
        assertEquals(503, ex.getStatusCode().value());
    }
    @Test
    void negativePriceIsRejected() {
        var invalid = new Item(
                "WATER", "WATER", "Water", "M3", -1L);
        var ex = assertThrows(
                ResponseStatusException.class,
                () -> PropertyPricingValidator.select(
                        response(List.of(
                                policy(List.of(invalid)))),
                        propertyId, date, List.of("WATER")));
        assertEquals(503, ex.getStatusCode().value());
    }
    @Test
    void exclusiveEndDateIsRespected() {
        var expired = new Policy(
                policyId, 1,
                date.minusDays(5), date,
                List.of(water), null);
        var ex = assertThrows(
                ResponseStatusException.class,
                () -> PropertyPricingValidator.select(
                        response(List.of(expired)),
                        propertyId, date, List.of("WATER")));
        assertEquals(409, ex.getStatusCode().value());
    }
    @Test
    void unchangedPolicyIsAccepted() {
        assertDoesNotThrow(
                () -> PropertyPricingValidator.requireUnchanged(
                        select(List.of("WATER")),
                        policyId, 1));
    }
    @Test
    void stalePolicyVersionIsRejected() {
        var ex = assertThrows(
                ResponseStatusException.class,
                () -> PropertyPricingValidator.requireUnchanged(
                        select(List.of("WATER")),
                        policyId, 2));
        assertEquals(409, ex.getStatusCode().value());
        assertEquals("PRICING_PREVIEW_CHANGED",
                ex.getReason());
    }
}
