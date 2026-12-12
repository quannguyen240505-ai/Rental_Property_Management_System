package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import com.rental.billing.dto.ContractBillingContext;
import com.rental.billing.dto.ContractBillingContext.OccupancyInterval;
import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.service.PropertyPricingClient;
import com.rental.billing.service.RentalBillingContextClient;
import com.rental.billing.service.RentalInvoiceDraftService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class RentalInvoiceDraftMySqlIT extends MySqlIntegrationTestSupport {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @Autowired RentalInvoiceDraftService drafts;
    @MockitoBean RentalBillingContextClient rental;
    @MockitoBean PropertyPricingClient pricing;
    private final UUID contractId = UUID.randomUUID();
    private final UUID tenantId = UUID.randomUUID();

    @BeforeEach
    void rentalContext() {
        when(rental.fetch(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, owner))
                .thenReturn(context(3100000, "a"));
        when(pricing.atPeriodStart(UUID.fromString(propertyId), LocalDate.of(2026, 2, 28), owner))
                .thenReturn(new PropertyPricingClient.Policy(UUID.randomUUID(), 3, LocalDate.of(2026, 2, 1), null,
                        List.of(new PropertyPricingClient.Item("INTERNET_WASTE", "SERVICE_FEE",
                                "Internet and waste", "PERSON_MONTH", 50000L))));
    }

    @Test
    void retainsTheOriginalSnapshotAcrossCancelledDraftReplacement() {
        var original = create(null);
        UUID originalId = UUID.fromString(original.id());
        assertEquals(InvoiceStatus.DRAFT, original.status());
        assertEquals(1500000, original.totalAmount());
        assertEquals(1500000, original.lines().getFirst().amount());
        assertNull(original.billingPeriod());
        assertEquals(2, jdbc.queryForObject("SELECT rental_period_number FROM invoices WHERE id=?", Integer.class, original.id()));
        var snapshot = snapshot(original);
        assertEquals("2026-02-28", snapshot.path("periodStart").asString());
        assertEquals("2026-03-31", snapshot.path("periodEndExclusive").asString());
        assertEquals("2026-03-15", snapshot.path("billableUntilExclusive").asString());
        assertEquals(3100000L, snapshot.path("rentAmount").asLong());
        assertEquals(1, snapshot.path("termsVersion").asInt());
        assertEquals("sha256:" + "a".repeat(64), snapshot.path("contextFingerprint").asString());
        assertEquals("RENTAL_PERIOD_INVOICE_NOT_ISSUABLE",
                assertThrows(ResponseStatusException.class, () -> invoices.issue(originalId, owner)).getReason());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> create(originalId)).getStatusCode().value());

        invoices.cancel(originalId, "Replace draft", owner);
        assertEquals("REPLACEMENT_SOURCE_REQUIRED",
                assertThrows(ResponseStatusException.class, () -> create(null)).getReason());
        when(rental.fetch(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, owner))
                .thenReturn(context(6200000, "b"));
        var replacement = create(originalId);
        assertEquals(original.id(), replacement.replacesInvoiceId());
        assertEquals(3000000, replacement.totalAmount());
        assertEquals(6200000L, snapshot(replacement).path("rentAmount").asLong());
        assertEquals(snapshot, snapshot(original));
        assertEquals("REPLACEMENT_SOURCE_ALREADY_USED",
                assertThrows(ResponseStatusException.class, () -> create(originalId)).getReason());
    }

    @Test
    void snapshotsOnlyApplicableFeesAtThePeriodStartPriceAndProratesCertifiedPersonDays() {
        var draft = drafts.create(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, null,
                java.util.Set.of("INTERNET_WASTE"), owner);
        assertEquals(1_524_194L, draft.totalAmount());
        var snapshot = snapshot(draft);
        assertEquals(3, snapshot.at("/pricingPolicy/version").asInt());
        assertEquals("INTERNET_WASTE", snapshot.at("/fees/0/item/chargeCode").asString());
        assertEquals(15, snapshot.at("/fees/0/quantityNumerator").asLong());
        assertEquals(31, snapshot.at("/fees/0/quantityDenominator").asLong());
        assertEquals(24_194, snapshot.at("/fees/0/amount").asLong());
    }

    @Test
    void legacyIssuedMonthKeepsItsIdentityAndCannotActAsARentalReplacement() {
        var legacy = invoices.create(new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId),
                contractId, tenantId, "2026-02", List.of(new InvoiceLineRequest(InvoiceLineType.RENT,
                        "Legacy rent", BigDecimal.ONE, 1000L))), owner);
        var issued = invoices.issue(UUID.fromString(legacy.id()), owner);
        assertEquals("REPLACEMENT_SOURCE_MISMATCH", assertThrows(ResponseStatusException.class,
                () -> create(UUID.fromString(issued.id()))).getReason());
        create(null);
        var unchanged = invoices.findById(UUID.fromString(legacy.id()), owner);
        assertEquals(issued, unchanged);
        assertEquals(0, count("SELECT COUNT(*) FROM billing_rental_context_snapshots WHERE invoice_id=?", legacy.id()));
        assertNull(jdbc.queryForObject("SELECT rental_period_number FROM invoices WHERE id=?", Integer.class, legacy.id()));
    }

    @Test
    void concurrentDraftsCanPersistOnlyOneInvoiceAndSnapshot() throws Exception {
        var barrier = new CyclicBarrier(2);
        java.util.concurrent.Callable<Integer> create = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            try {
                create(null);
                return 201;
            } catch (ResponseStatusException ex) {
                return ex.getStatusCode().value();
            }
        };
        var first = workers.submit(create);
        var second = workers.submit(create);
        var statuses = java.util.stream.Stream.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS))
                .sorted().toList();
        assertEquals(List.of(201, 409), statuses);
        assertEquals(1, count("SELECT COUNT(*) FROM invoices WHERE contract_id=?", contractId.toString()));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM billing_rental_context_snapshots s JOIN invoices i ON s.invoice_id=i.id
                WHERE i.contract_id=?
                """, contractId.toString()));
    }

    @Test
    void rollsBackTheSnapshotAndRejectsUnavailableRentalContextBeforeWriting() {
        String draftId = newTransaction().execute(status -> {
            var draft = create(null);
            assertNotNull(snapshot(draft));
            status.setRollbackOnly();
            return draft.id();
        });
        assertEquals(0, count("SELECT COUNT(*) FROM invoices WHERE id=?", draftId));
        assertEquals(0, count("SELECT COUNT(*) FROM billing_rental_context_snapshots WHERE invoice_id=?", draftId));
        when(rental.fetch(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, owner))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "RENTAL_BILLING_CONTEXT_REJECTED"));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> create(null)).getStatusCode().value());
        assertEquals(0, count("SELECT COUNT(*) FROM invoices WHERE contract_id=?", contractId.toString()));
    }

    private tools.jackson.databind.JsonNode snapshot(InvoiceResponse invoice) {
        return JSON.readTree(jdbc.queryForObject(
                "SELECT context_body FROM billing_rental_context_snapshots WHERE invoice_id=?", String.class, invoice.id()));
    }

    private InvoiceResponse create(UUID replaces) {
        return drafts.create(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, replaces, owner);
    }

    private ContractBillingContext context(long rent, String fingerprintCharacter) {
        var start = LocalDate.of(2026, 2, 28);
        var end = LocalDate.of(2026, 3, 15);
        return new ContractBillingContext(contractId, UUID.fromString(propertyId), UUID.fromString(roomId), tenantId,
                "ACTIVE", LocalDate.of(2026, 1, 31), end, 2, start, LocalDate.of(2026, 3, 31), end, rent, 1,
                List.of(new OccupancyInterval(tenantId, start, end)), "sha256:" + fingerprintCharacter.repeat(64));
    }
}
