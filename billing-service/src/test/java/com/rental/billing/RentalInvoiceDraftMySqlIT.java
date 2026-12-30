package com.rental.billing;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import com.rental.billing.dto.ContractBillingContext;
import com.rental.billing.dto.ContractBillingContext.OccupancyInterval;
import com.rental.billing.dto.InvoiceLineRequest;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.dto.InvoiceResponse;
import com.rental.billing.dto.RentalMeter;
import com.rental.billing.entity.UtilityType;
import com.rental.billing.entity.InvoiceLineType;
import com.rental.billing.entity.InvoiceStatus;
import com.rental.billing.service.PropertyPricingClient;
import com.rental.billing.service.RentalBillingContextClient;
import com.rental.billing.service.RentalInvoiceDraftService;
import com.rental.billing.service.RentalMeterService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterEach;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

class RentalInvoiceDraftMySqlIT extends MySqlIntegrationTestSupport {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @Autowired RentalInvoiceDraftService drafts;
    @Autowired RentalMeterService meters;
    @MockitoBean RentalBillingContextClient rental;
    @MockitoBean PropertyPricingClient pricing;
    private final UUID contractId = UUID.randomUUID();
    private final UUID tenantId = UUID.randomUUID();

    private static final Instant OPEN = Instant.parse("2026-02-27T17:00:00Z");
    private static final Instant CLOSE = Instant.parse("2026-03-14T17:00:00Z");
    private UUID electricMeter;
    private UUID waterMeter;
    private byte[] evidence;
    private final org.springframework.security.core.Authentication staff = new UsernamePasswordAuthenticationToken(
            UUID.randomUUID().toString(), null, List.of(new SimpleGrantedAuthority("ROLE_STAFF")));

    @BeforeEach
    void rentalContext() throws Exception {
        when(rental.fetch(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, owner))
                .thenReturn(context(3100000, "a"));
        when(pricing.atPeriodStart(UUID.fromString(propertyId), LocalDate.of(2026, 2, 28), owner))
                .thenReturn(new PropertyPricingClient.Policy(UUID.randomUUID(), 3, LocalDate.of(2026, 2, 1), null,
                        List.of(new PropertyPricingClient.Item("INTERNET_WASTE", "SERVICE_FEE",
                                        "Internet and waste", "PERSON_MONTH", 50000L),
                                new PropertyPricingClient.Item("PARKING", "SERVICE_FEE", "Parking", "ROOM_MONTH", 0L),
                                new PropertyPricingClient.Item("ELECTRICITY", "ELECTRICITY", "Electricity", "KWH", 3500L),
                                new PropertyPricingClient.Item("WATER", "WATER", "Water", "M3", 15000L))));
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", bytes);
        evidence = bytes.toByteArray();
        electricMeter = register(UtilityType.ELECTRICITY);
        waterMeter = register(UtilityType.WATER);
        verify(record(electricMeter, OPEN, "100", null, null, null));
        verify(record(waterMeter, OPEN, "12", null, null, null));
    }

    @AfterEach
    void removeMeterFixtures() {
        while (jdbc.update("""
                DELETE r FROM rental_meter_readings r
                JOIN room_utility_meters m ON m.id = r.meter_id
                LEFT JOIN rental_meter_readings newer ON newer.supersedes_id = r.id
                WHERE m.room_id = ? AND newer.id IS NULL
                """, roomId) > 0) {
            // Delete revisions before their predecessors.
        }
        jdbc.update("DELETE FROM room_utility_meters WHERE room_id = ?", roomId);
    }

    @Test
    void retainsTheOriginalSnapshotAcrossCancelledDraftReplacement() {
        zeroUsage();
        var original = create(null);
        UUID originalId = UUID.fromString(original.id());
        assertEquals(InvoiceStatus.DRAFT, original.status());
        assertEquals(1500000, original.totalAmount());
        assertEquals(1500000, original.lines().stream().filter(line -> line.lineType() == InvoiceLineType.RENT)
                .findFirst().orElseThrow().amount());
        assertNull(original.billingPeriod());
        assertEquals(2, jdbc.queryForObject("SELECT rental_period_number FROM invoices WHERE id=?", Integer.class, original.id()));
        var snapshot = snapshot(original);
        assertEquals("2026-02-28", snapshot.path("periodStart").asString());
        assertEquals("2026-03-31", snapshot.path("periodEndExclusive").asString());
        assertEquals("2026-03-15", snapshot.path("billableUntilExclusive").asString());
        assertEquals(3100000L, snapshot.path("rentAmount").asLong());
        assertEquals(1, snapshot.path("termsVersion").asInt());
        assertEquals("sha256:" + "a".repeat(64), snapshot.path("contextFingerprint").asString());
        assertEquals(3, original.lines().size());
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
        verify(record(electricMeter, CLOSE, "102", null, null, null));
        verify(record(waterMeter, CLOSE, "13", null, null, null));
        when(rental.fetch(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, owner))
                .thenReturn(context(3100000, "a", List.of("ELECTRICITY", "INTERNET_WASTE", "PARKING", "WATER"), 1L));
        var draft = create(null);
        assertEquals(1_546_194L, draft.totalAmount());
        var snapshot = snapshot(draft);
        assertEquals(3, snapshot.at("/pricingPolicy/version").asInt());
        assertEquals("INTERNET_WASTE", snapshot.at("/fees/0/item/chargeCode").asString());
        assertEquals(15, snapshot.at("/fees/0/quantityNumerator").asLong());
        assertEquals(31, snapshot.at("/fees/0/quantityDenominator").asLong());
        assertEquals(24_194, snapshot.at("/fees/0/amount").asLong());
        assertEquals("PARKING", snapshot.at("/fees/1/item/chargeCode").asString());
        assertEquals(0, snapshot.at("/fees/1/amount").asLong());
        assertEquals(5, draft.lines().size());
        assertEquals(1, draft.lines().stream().filter(line -> line.lineType() == InvoiceLineType.ELECTRICITY).count());
        assertEquals(1, draft.lines().stream().filter(line -> line.lineType() == InvoiceLineType.WATER).count());
    }

    static java.util.stream.Stream<Arguments> applicableUtilityCases() {
        return java.util.stream.Stream.of(
                Arguments.of(List.of("CLEANING"), 1_530_000L, 0, 0),
                Arguments.of(List.of("ELECTRICITY"), 1_517_500L, 1, 0),
                Arguments.of(List.of("WATER"), 1_600_000L, 0, 1),
                Arguments.of(List.of("ELECTRICITY", "WATER"), 1_617_500L, 1, 1),
                Arguments.of(List.of(), 1_500_000L, 0, 0));
    }

    @ParameterizedTest
    @MethodSource("applicableUtilityCases")
    void onlyConfirmedUtilitiesAffectLinesTotalsAndHistoricalSnapshots(
            List<String> fees, long total, int electricityLines, int waterLines) {
        // AF10: both meters have chargeable usage even when Rental confirms only CLEANING.
        var electricClosing = record(electricMeter, CLOSE, "105", null, null, null);
        var waterClosing = record(waterMeter, CLOSE, "17", null, null, null);
        verify(electricClosing);
        verify(waterClosing);
        var property = UUID.fromString(propertyId);
        var room = UUID.fromString(roomId);
        when(rental.fetch(contractId, room, property, 2, owner))
                .thenReturn(context(3100000, "a", fees, 1L));
        when(pricing.atPeriodStart(property, LocalDate.of(2026, 2, 28), owner))
                .thenReturn(new PropertyPricingClient.Policy(UUID.randomUUID(), 3, LocalDate.of(2026, 2, 1), null,
                        List.of(new PropertyPricingClient.Item("CLEANING", "SERVICE_FEE", "Cleaning", "ROOM_MONTH", 62000L),
                                new PropertyPricingClient.Item("ELECTRICITY", "ELECTRICITY", "Electricity", "KWH", 3500L),
                                new PropertyPricingClient.Item("WATER", "WATER", "Water", "M3", 20000L))));
        var draft = create(null);
        assertEquals(total, draft.totalAmount());
        assertEquals(total, draft.lines().stream().mapToLong(line -> line.amount()).sum());
        assertEquals(electricityLines, draft.lines().stream().filter(line -> line.lineType() == InvoiceLineType.ELECTRICITY).count());
        assertEquals(waterLines, draft.lines().stream().filter(line -> line.lineType() == InvoiceLineType.WATER).count());
        assertEquals(1 + (fees.contains("CLEANING") ? 1 : 0) + electricityLines + waterLines, draft.lines().size());
        var original = snapshot(draft);
        assertEquals(electricityLines + waterLines, original.path("utilities").size());
        assertEquals(JSON.valueToTree(fees), original.path("applicableFees"));
        var issued = invoices.issue(UUID.fromString(draft.id()), owner);
        assertEquals(InvoiceStatus.ISSUED, issued.status());
        // Later Rental terms and meter corrections cannot rewrite an issued invoice or its evidence.
        when(rental.fetch(contractId, room, property, 2, owner))
                .thenReturn(context(6200000, "b", List.of("ELECTRICITY", "WATER"), 2L));
        verify(record(electricMeter, CLOSE, "106", null, null, electricClosing.id()));
        verify(record(waterMeter, CLOSE, "18", null, null, waterClosing.id()));
        assertEquals(issued, invoices.findById(UUID.fromString(draft.id()), owner));
        assertEquals(original, snapshot(draft));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(UtilityType.class)
    void uncontractedUtilityNeedsNeitherClosingReadingNorPrice(UtilityType selected) {
        var selectedMeter = selected == UtilityType.ELECTRICITY ? electricMeter : waterMeter;
        verify(record(selectedMeter, CLOSE, selected == UtilityType.ELECTRICITY ? "105" : "17", null, null, null));
        var property = UUID.fromString(propertyId);
        when(rental.fetch(contractId, UUID.fromString(roomId), property, 2, owner))
                .thenReturn(context(3100000, "a", List.of(selected.name()), 1L));
        var unit = selected == UtilityType.ELECTRICITY ? "KWH" : "M3";
        long rate = selected == UtilityType.ELECTRICITY ? 3500L : 20000L;
        when(pricing.atPeriodStart(property, LocalDate.of(2026, 2, 28), owner))
                .thenReturn(new PropertyPricingClient.Policy(UUID.randomUUID(), 3, LocalDate.of(2026, 2, 1), null,
                        List.of(new PropertyPricingClient.Item(selected.name(), selected.name(), selected.name(), unit, rate))));
        var draft = create(null);
        assertEquals(1_500_000L + 5 * rate, draft.totalAmount());
        assertEquals(2, draft.lines().size());
        assertEquals(1, snapshot(draft).path("utilities").size());
        assertEquals(InvoiceStatus.ISSUED, invoices.issue(UUID.fromString(draft.id()), owner).status());
    }

    @Test
    void legacyIssuedMonthKeepsItsIdentityAndCannotActAsARentalReplacement() {
        zeroUsage();
        var legacy = seedHistoricalDraft(new InvoiceRequest(UUID.fromString(propertyId), UUID.fromString(roomId),
                contractId, tenantId, "2026-02", List.of(new InvoiceLineRequest(InvoiceLineType.RENT,
                        "Legacy rent", BigDecimal.ONE, 1000L))), owner);
        var issued = issueHistoricalFixture(UUID.fromString(legacy.id()), owner);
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
        zeroUsage();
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
        zeroUsage();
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

    @Test
    void requiresVerifiedBoundariesAndPricesActualUsageAcrossReplacement() {
        var replacement = record(electricMeter, Instant.parse("2026-03-07T07:00:00Z"), "110.125", "new-electric",
                "2.250", null);
        verify(replacement);
        var end = record(replacement.replacementMeterId(), CLOSE, "5.000", null, null, null);
        assertEquals(end, record(replacement.replacementMeterId(), CLOSE, "5.000", null, null, null));
        assertEquals("READING_ALREADY_RECORDED", assertThrows(ResponseStatusException.class,
                () -> record(replacement.replacementMeterId(), CLOSE, "6.000", null, null, null)).getReason());
        verify(record(waterMeter, CLOSE, "12", null, null, null));

        assertEquals("VERIFIED_METER_BOUNDARY_REQUIRED_ELECTRICITY",
                assertThrows(ResponseStatusException.class, () -> create(null)).getReason());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> meters.decide(UUID.fromString(roomId), UUID.fromString(propertyId), end.id(),
                        new RentalMeter.Decision(RentalMeter.Action.VERIFY, null), staff)).getStatusCode());

        verify(end);
        var draft = create(null);
        var utility = draft.lines().stream().filter(line -> line.lineType() == InvoiceLineType.ELECTRICITY)
                .findFirst().orElseThrow();
        assertEquals(new BigDecimal("12.875"), utility.quantity());
        assertEquals(3500L, utility.unitPrice());
        assertEquals(45063L, utility.amount());
        assertEquals(1_545_063L, draft.totalAmount());
        var snapshot = snapshot(draft);
        assertEquals(2, snapshot.at("/utilities/0/segments").size());
        assertEquals(replacement.evidenceUrl(), snapshot.at("/utilities/0/segments/0/closing/evidenceUrl").asString());
        var issued = invoices.issue(UUID.fromString(draft.id()), owner);
        assertEquals(InvoiceStatus.ISSUED, issued.status());
        verify(record(replacement.replacementMeterId(), CLOSE, "6", null, null, end.id()));
        assertEquals(snapshot, snapshot(draft));
        assertEquals(issued, invoices.findById(UUID.fromString(draft.id()), owner));
    }

    @Test
    void rejectsDecreasingAndFutureReadingsIncludingReplacementCorrections() {
        var middle = Instant.parse("2026-03-07T07:00:00Z");
        assertEquals("METER_INDEX_DECREASED", assertThrows(ResponseStatusException.class,
                () -> record(electricMeter, middle, "99", null, null, null)).getReason());
        assertEquals("INVALID_MEASURED_AT", assertThrows(ResponseStatusException.class,
                () -> record(waterMeter, Instant.now().plusSeconds(3600), "13", null, null, null)).getReason());
        var replacement = record(electricMeter, middle, "104", "replacement", "2", null);
        assertEquals("METER_INDEX_DECREASED", assertThrows(ResponseStatusException.class,
                () -> record(replacement.replacementMeterId(), CLOSE, "1", null, null, null)).getReason());
        verify(record(replacement.replacementMeterId(), CLOSE, "4", null, null, null));
        assertEquals("METER_INDEX_DECREASED", assertThrows(ResponseStatusException.class,
                () -> record(electricMeter, middle, "104", null, "5", replacement.id())).getReason());
        assertEquals("METER_INDEX_DECREASED", assertThrows(ResponseStatusException.class,
                () -> record(electricMeter, middle.minusSeconds(60), "105", null, null, null)).getReason());
    }

    @Test
    void pricesFullPeriodAt18000VndAndIssuesOnlyOneInvoice() {
        var room = UUID.fromString(roomId);
        var property = UUID.fromString(propertyId);
        var start = LocalDate.of(2026, 2, 28);
        var end = LocalDate.of(2026, 3, 31);
        var codes = List.of("ELECTRICITY", "WATER", "INTERNET_WASTE");
        when(rental.fetch(contractId, room, property, 2, owner)).thenReturn(new ContractBillingContext(
                contractId, property, room, tenantId, "ACTIVE", LocalDate.of(2026, 1, 31), end, 2,
                start, end, end, 10000L, 1, List.of(new OccupancyInterval(tenantId, start, end)),
                "sha256:" + "c".repeat(64), codes, "CONFIRMED", 1L, fingerprint(codes)));
        when(pricing.atPeriodStart(property, start, owner)).thenReturn(new PropertyPricingClient.Policy(
                UUID.randomUUID(), 4, start, null, List.of(
                        new PropertyPricingClient.Item("ELECTRICITY", "ELECTRICITY", "Điện", "KWH", 1000L),
                        new PropertyPricingClient.Item("WATER", "WATER", "Nước", "M3", 1000L),
                        new PropertyPricingClient.Item("INTERNET_WASTE", "SERVICE_FEE", "Internet/vệ sinh",
                                "PERSON_MONTH", 1000L))));
        var close = Instant.parse("2026-03-30T17:00:00Z");
        verify(record(electricMeter, close, "105", null, null, null));
        verify(record(waterMeter, close, "14", null, null, null));
        var draft = create(null);
        assertEquals(18000, draft.totalAmount());
        assertEquals(List.of(1000L, 2000L, 5000L, 10000L),
                draft.lines().stream().map(line -> line.amount()).sorted().toList());
        assertEquals(InvoiceStatus.ISSUED, invoices.issue(UUID.fromString(draft.id()), owner).status());
        assertThrows(ResponseStatusException.class, () -> create(null));
        assertEquals(1, count("SELECT COUNT(*) FROM invoices WHERE contract_id=?", contractId.toString()));
    }

    @Test
    void rejectsStaffOutsideTheAssignedPropertyBeforeReturningMeterHistory() {
        UUID otherProperty = UUID.randomUUID();
        org.mockito.Mockito.doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN))
                .when(meterPropertyVerifier).verify(roomId, otherProperty.toString());
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
                () -> meters.list(UUID.fromString(roomId), otherProperty, null, staff)).getStatusCode());
    }

    @Test
    void rejectsDisputedOrSupersededSourceAndChangedRentalContext() {
        var end = record(electricMeter, CLOSE, "100", null, null, null);
        verify(end);
        verify(record(waterMeter, CLOSE, "12", null, null, null));
        var draft = create(null);
        UUID id = UUID.fromString(draft.id());
        var original = snapshot(draft);

        when(rental.fetch(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, owner))
                .thenReturn(context(6200000, "b"));
        assertEquals("RENTAL_DRAFT_SOURCE_CHANGED",
                assertThrows(ResponseStatusException.class, () -> invoices.issue(id, owner)).getReason());
        when(rental.fetch(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, owner))
                .thenReturn(context(3100000, "a"));

        meters.decide(UUID.fromString(roomId), UUID.fromString(propertyId), end.id(),
                new RentalMeter.Decision(RentalMeter.Action.DISPUTE, "Unreadable label"), owner);
        assertEquals("VERIFIED_METER_BOUNDARY_REQUIRED_ELECTRICITY",
                assertThrows(ResponseStatusException.class, () -> invoices.issue(id, owner)).getReason());

        verify(record(electricMeter, CLOSE, "100", null, null, end.id()));
        assertEquals("RENTAL_DRAFT_SOURCE_CHANGED",
                assertThrows(ResponseStatusException.class, () -> invoices.issue(id, owner)).getReason());
        assertEquals(original, snapshot(draft));
    }

    private UUID register(UtilityType type) {
        return meters.register(new RentalMeter.Register(UUID.fromString(propertyId), UUID.fromString(roomId),
                type, type.name(), OPEN), owner).id();
    }

    private RentalMeter.Reading record(UUID meter, Instant time, String value, String serial, String initial, UUID correction) {
        return meters.record(new RentalMeter.Measure(UUID.fromString(propertyId), UUID.fromString(roomId), meter, time,
                new BigDecimal(value), serial, initial == null ? null : new BigDecimal(initial), correction,
                correction != null ? "Correct the index" : serial != null ? "Replaced meter" : null),
                new MockMultipartFile("image", "meter.png", "image/png", evidence), correction == null ? staff : owner);
    }

    private void verify(RentalMeter.Reading reading) {
        meters.decide(UUID.fromString(roomId), UUID.fromString(propertyId), reading.id(),
                new RentalMeter.Decision(RentalMeter.Action.VERIFY, null), owner);
    }

    private void zeroUsage() {
        verify(record(electricMeter, CLOSE, "100", null, null, null));
        verify(record(waterMeter, CLOSE, "12", null, null, null));
    }

    private tools.jackson.databind.JsonNode snapshot(InvoiceResponse invoice) {
        return JSON.readTree(jdbc.queryForObject(
                "SELECT context_body FROM billing_rental_context_snapshots WHERE invoice_id=?", String.class, invoice.id()));
    }

    private InvoiceResponse create(UUID replaces) {
        return drafts.create(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, replaces, owner);
    }

    private ContractBillingContext context(long rent, String fingerprintCharacter) {
        // These existing meter/replacement tests exercise both explicitly contracted utilities.
        return context(rent, fingerprintCharacter, List.of("ELECTRICITY", "WATER"), 1L);
    }

    private ContractBillingContext context(long rent, String fingerprintCharacter, List<String> fees, Long version) {
        var start = LocalDate.of(2026, 2, 28);
        var end = LocalDate.of(2026, 3, 15);
        return new ContractBillingContext(contractId, UUID.fromString(propertyId), UUID.fromString(roomId), tenantId,
                "ACTIVE", LocalDate.of(2026, 1, 31), end, 2, start, LocalDate.of(2026, 3, 31), end, rent, 1,
                List.of(new OccupancyInterval(tenantId, start, end)), "sha256:" + fingerprintCharacter.repeat(64), fees,
                fees == null ? "UNSPECIFIED" : "CONFIRMED", version, fees == null ? null : fingerprint(fees));
    }

    private String fingerprint(List<String> fees) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(JSON.writeValueAsBytes(fees.stream().distinct().sorted().toList())));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
    }

    @Test
    void rejectsUnspecifiedOverrideAndMissingPriceWithoutPersisting() {
        var room = UUID.fromString(roomId);
        var property = UUID.fromString(propertyId);
        when(rental.fetch(contractId, room, property, 2, owner))
                .thenReturn(context(3100000, "a", null, 0L));
        assertEquals("APPLICABLE_FEES_UNSPECIFIED", assertThrows(ResponseStatusException.class,
                () -> create(null)).getReason());
        when(rental.fetch(contractId, room, property, 2, owner))
                .thenReturn(context(3100000, "a", List.of("UNKNOWN_FEE"), 1L));
        assertEquals("APPLICABLE_FEES_MISMATCH", assertThrows(ResponseStatusException.class,
                () -> drafts.create(contractId, room, property, 2, null, java.util.Set.of(), owner)).getReason());
        assertEquals("APPLICABLE_FEE_PRICE_MISSING", assertThrows(ResponseStatusException.class,
                () -> create(null)).getReason());
        assertEquals(0, count("SELECT COUNT(*) FROM invoices WHERE contract_id=?", contractId.toString()));
    }

    @Test
    void revalidatesFeeVersionAndPolicySeparatelyBeforeIssue() {
        zeroUsage();
        when(rental.fetch(contractId, UUID.fromString(roomId), UUID.fromString(propertyId), 2, owner))
                .thenReturn(context(3100000, "a", List.of(), 1L));
        var draft = create(null);
        var id = UUID.fromString(draft.id());
        var original = snapshot(draft);
        var room = UUID.fromString(roomId);
        var property = UUID.fromString(propertyId);
        assertTrue(original.path("applicableFees").isArray());
        assertEquals(0, original.path("applicableFees").size());
        when(rental.fetch(contractId, room, property, 2, owner))
                .thenReturn(context(3100000, "a", null, 0L));
        assertEquals("APPLICABLE_FEES_UNSPECIFIED", assertThrows(ResponseStatusException.class,
                () -> invoices.issue(id, owner)).getReason());
        when(rental.fetch(contractId, room, property, 2, owner))
                .thenReturn(context(3100000, "a", List.of(), 2L));
        assertEquals("RENTAL_DRAFT_SOURCE_CHANGED", assertThrows(ResponseStatusException.class,
                () -> invoices.issue(id, owner)).getReason());
        when(rental.fetch(contractId, room, property, 2, owner))
                .thenReturn(context(3100000, "a", List.of("INTERNET_WASTE"), 1L));
        assertEquals("RENTAL_DRAFT_SOURCE_CHANGED", assertThrows(ResponseStatusException.class,
                () -> invoices.issue(id, owner)).getReason());
        when(rental.fetch(contractId, room, property, 2, owner))
                .thenReturn(context(3100000, "a", List.of(), 1L));
        var policy = pricing.atPeriodStart(property, LocalDate.of(2026, 2, 28), owner);
        when(pricing.atPeriodStart(property, LocalDate.of(2026, 2, 28), owner))
                .thenReturn(new PropertyPricingClient.Policy(policy.policyId(), policy.version() + 1,
                        policy.effectiveFrom(), policy.effectiveTo(), policy.items()));
        assertEquals("RENTAL_DRAFT_SOURCE_CHANGED", assertThrows(ResponseStatusException.class,
                () -> invoices.issue(id, owner)).getReason());
        assertEquals(original, snapshot(draft));
        assertEquals(InvoiceStatus.DRAFT, invoices.findById(id, owner).status());
        when(pricing.atPeriodStart(property, LocalDate.of(2026, 2, 28), owner)).thenReturn(policy);
        assertEquals(InvoiceStatus.ISSUED, invoices.issue(id, owner).status());
        assertEquals(original, snapshot(draft));
    }
    @Test
    void oldRentalDraftWithoutFeeEvidenceRequiresReplacement() {
        zeroUsage();
        var draft = create(null);
        jdbc.update("UPDATE billing_rental_context_snapshots SET context_body = JSON_REMOVE(context_body, '$.applicableFees') WHERE invoice_id=?",
                draft.id());
        var old = snapshot(draft);
        assertEquals("RENTAL_DRAFT_REPLACEMENT_REQUIRED", assertThrows(ResponseStatusException.class,
                () -> invoices.issue(UUID.fromString(draft.id()), owner)).getReason());
        assertEquals(old, snapshot(draft));
    }

    @Test
    void rentalIssueAndNotificationRollBackTogether() {
        zeroUsage();
        var draft = create(null);
        var id = UUID.fromString(draft.id());
        var original = snapshot(draft);
        newTransaction().executeWithoutResult(status -> {
            assertEquals(InvoiceStatus.ISSUED, invoices.issue(id, owner).status());
            assertEquals(1, count("SELECT COUNT(*) FROM billing_notification_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.entityId'))=?", draft.id()));
            status.setRollbackOnly();
        });
        assertEquals(InvoiceStatus.DRAFT, invoices.findById(id, owner).status());
        assertEquals(0, count("SELECT COUNT(*) FROM billing_notification_outbox WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(body USING utf8mb4), '$.entityId'))=?", draft.id()));
        assertEquals(original, snapshot(draft));
        assertEquals(InvoiceStatus.ISSUED, invoices.issue(id, owner).status());
    }
}
