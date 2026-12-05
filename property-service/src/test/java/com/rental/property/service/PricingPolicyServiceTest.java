package com.rental.property.service;

import com.rental.property.dto.PricingContract;
import com.rental.property.entity.PricingPolicy;
import com.rental.property.entity.Property;
import com.rental.property.repository.PricingPolicyRepository;
import com.rental.property.repository.PropertyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PricingPolicyServiceTest {
    private final PropertyRepository properties = mock(PropertyRepository.class);
    private final PricingPolicyRepository policies = mock(PricingPolicyRepository.class);
    private final PricingPolicyService service = new PricingPolicyService(properties, policies);
    private final UUID id = UUID.randomUUID(), actor = UUID.randomUUID();
    private final Property property = new Property();
    private final LocalDate first = LocalDate.of(2099, 1, 1), second = first.plusMonths(1);

    @BeforeEach void setup() {
        when(properties.existsById(id)).thenReturn(true);
        when(properties.findByIdForUpdate(id)).thenReturn(Optional.of(property));
        when(policies.saveAndFlush(any(PricingPolicy.class))).thenAnswer(i -> i.getArgument(0));
    }
    private PricingContract.ItemInput item(String amount) {
        return new PricingContract.ItemInput("ELECTRICITY", "ELECTRICITY", "Electricity", "KWH", new BigDecimal(amount));
    }
    private PricingContract.Update update(LocalDate date, String amount) { return new PricingContract.Update(date, List.of(item(amount))); }
    private PricingPolicy old() { return new PricingPolicy(property, 1, first, actor,
            List.of(new PricingContract.Item("ELECTRICITY", "ELECTRICITY", "Electricity", "KWH", 3500L))); }
    private void status(int code, org.junit.jupiter.api.function.Executable action) {
        assertEquals(code, assertThrows(ResponseStatusException.class, action).getStatusCode().value());
    }
    @Test void noPolicyIsEmpty() { assertTrue(service.read(id, first, second).policies().isEmpty()); }
    @Test void equalDatesRejected() { status(400, () -> service.read(id, first, first)); }
    @Test void reversedDatesRejected() { status(400, () -> service.read(id, second, first)); }
    @Test void missingProperty() { when(properties.existsById(id)).thenReturn(false); status(404, () -> service.read(id, first, second)); }
    @Test void missingPropertyOnWrite() { when(properties.findByIdForUpdate(id)).thenReturn(Optional.empty()); status(404, () -> service.publish(id, actor, update(first, "3500"))); }
    @Test void zeroIsExplicitPrice() { var p = service.publish(id, actor, update(first, "0")); assertEquals(0L, p.items().getFirst().unitPrice()); assertEquals(1, p.version()); }
    @Test void negativeRejected() { status(400, () -> service.publish(id, actor, update(first, "-1"))); verifyNoInteractions(policies); }
    @Test void fractionalRejected() { status(400, () -> service.publish(id, actor, update(first, "1.5"))); }
    @Test void missingPriceRejected() { status(400, () -> service.publish(id, actor, new PricingContract.Update(first, List.of(new PricingContract.ItemInput("WATER", "WATER", "Water", "M3", null))))); }
    @Test void duplicateChargeRejected() { status(400, () -> service.publish(id, actor, new PricingContract.Update(first, List.of(item("1"), item("2"))))); }
    @Test void wrongUnitRejected() { status(400, () -> service.publish(id, actor, new PricingContract.Update(first, List.of(new PricingContract.ItemInput("WATER", "WATER", "Water", "KWH", BigDecimal.ONE))))); }
    @Test void midMonthRejected() { status(400, () -> service.publish(id, actor, update(first.plusDays(1), "1"))); }
    @Test void newVersionClosesPreviousWithoutChangingItems() {
        var old = old(); when(policies.findFirstByProperty_IdOrderByEffectiveFromDesc(id)).thenReturn(Optional.of(old));
        var next = service.publish(id, actor, update(second, "4000"));
        assertEquals(second, old.getEffectiveTo()); assertEquals(3500L, old.toDto().items().getFirst().unitPrice());
        assertEquals(2, next.version()); assertNull(next.effectiveTo()); assertEquals(4000L, next.items().getFirst().unitPrice());
    }
    @Test void conflictingSameStartRejected() { when(policies.findFirstByProperty_IdOrderByEffectiveFromDesc(id)).thenReturn(Optional.of(old())); status(409, () -> service.publish(id, actor, update(first, "4000"))); }
    @Test void priorStartRejected() { when(policies.findFirstByProperty_IdOrderByEffectiveFromDesc(id)).thenReturn(Optional.of(old())); status(409, () -> service.publish(id, actor, update(first.minusMonths(1), "3500"))); }
    @Test void repeatedLatestPutIsIdempotent() { when(policies.findFirstByProperty_IdOrderByEffectiveFromDesc(id)).thenReturn(Optional.of(old())); assertEquals(1, service.publish(id, actor, update(first, "3500")).version()); verify(policies, never()).saveAndFlush(any()); }
    @Test void distinctFeeCodesCanShareLineType() {
        var p = service.publish(id, actor, new PricingContract.Update(first, List.of(
                new PricingContract.ItemInput("INTERNET", "SERVICE_FEE", "Internet", "ROOM_MONTH", BigDecimal.TEN),
                new PricingContract.ItemInput("CLEANING", "SERVICE_FEE", "Cleaning", "ROOM_MONTH", BigDecimal.ONE))));
        assertEquals(List.of("CLEANING", "INTERNET"), p.items().stream().map(PricingContract.Item::chargeCode).toList());
    }
}
