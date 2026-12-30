package com.rental.rental.service;

import com.rental.rental.controller.InternalTenantRecipientController;
import com.rental.rental.entity.CheckoutSettlement;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.entity.TenantProfile;
import com.rental.rental.integration.RentalWorkloadHttpClient;
import com.rental.rental.property.PropertyOccupancyHistoryClient;
import com.rental.rental.property.PropertyOccupancyHistoryClient.Occupancy;
import com.rental.rental.property.PropertyOccupyRequest;
import com.rental.rental.property.WorkloadTokenClient;
import com.rental.rental.repository.CheckoutSettlementRepository;
import com.rental.rental.repository.RentalContractRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

// Property and Auth are loopback HTTP fixtures. Rental repositories are mocked here.
class HistoricalTenantRecipientContractTest {
    private static final Instant EVENT = Instant.parse("2026-12-14T17:00:00.123456Z");
    private static final LocalDate VIETNAM_DATE = LocalDate.of(2026, 12, 15);
    private final UUID property = randomUUID();
    private final UUID room = randomUUID();
    private final UUID tenant = randomUUID();
    private final JsonMapper json = JsonMapper.builder().build();
    private final RentalContractRepository contracts = mock(RentalContractRepository.class);
    private final CheckoutSettlementRepository checkouts = mock(CheckoutSettlementRepository.class);
    private final RentalPropertyActivationService activations = mock(RentalPropertyActivationService.class);
    private final InternalTenantRecipientService dayLookup = mock(InternalTenantRecipientService.class);
    private final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();

    private HttpServer server;
    private InternalTenantRecipientController controller;
    private volatile Reply reply;

    @BeforeEach
    void startMockHttp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/token", exchange -> {
            capture(exchange);
            respond(exchange, new Reply(200, """
                    {"access_token":"mock-token","token_type":"Bearer","expires_in":300,
                     "scope":"property.occupancy-history.read"}
                    """));
        });
        server.createContext("/internal/properties/", exchange -> {
            capture(exchange);
            respond(exchange, reply);
        });
        server.start();
        var http = new RentalWorkloadHttpClient(json);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        var token = new WorkloadTokenClient(http, baseUrl + "/oauth2/token", "rental-property-lookup", "fixture-only");
        var history = new PropertyOccupancyHistoryClient(http, token, baseUrl);
        var service = new HistoricalTenantRecipientService(history,
                new HistoricalRecipientEvidence(contracts, activations, checkouts));
        controller = new InternalTenantRecipientController(dayLookup, Optional.of(service));
    }

    @AfterEach
    void stopMockHttp() {
        if (server != null) {
            server.stop(0);
        }
        verifyNoInteractions(dayLookup);
        assertTrue(requests.stream().noneMatch(r -> r.path().endsWith("/room-ids")));
    }

    @Test
    void exactOccupyBoundaryVietnamDateEchoAndWorkloadRequest() {
        var occupancy = candidate(room, tenant, EVENT, null);
        local(occupancy, ContractStatus.ACTIVE, null, true);
        history(EVENT, occupancy);
        var result = lookup(EVENT);
        assertEquals(List.of(tenant), result.tenantUserIds());
        assertEquals(EVENT, result.occurredAt());
        assertEquals(VIETNAM_DATE, result.asOf());
        assertEquals(property, result.propertyId());
        assertEquals("2026-12-14T17:00:00.123456Z", json.valueToTree(result).path("occurredAt").asString());

        var sent = new ArrayList<Request>();
        requests.drainTo(sent);
        String basic = Base64.getEncoder().encodeToString("rental-property-lookup:fixture-only"
                .getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(
                new Request("POST", "/oauth2/token", "Basic " + basic,
                        "grant_type=client_credentials&audience=property-service&scope=property.occupancy-history.read"),
                new Request("GET", "/internal/properties/" + property + "/occupancy-history?occurredAt=" + EVENT,
                        "Bearer mock-token", "")), sent);
    }

    @Test
    void sameDayHandoffAndRetryResolveTheOriginalEndedTenant() {
        var previous = candidate(room, tenant, EVENT.minusSeconds(600), EVENT.plusSeconds(60));
        UUID nextTenant = randomUUID();
        var next = candidate(room, nextTenant, EVENT.plusSeconds(120), null);
        local(previous, ContractStatus.ENDED, EVENT, true);
        local(next, ContractStatus.ACTIVE, null, true);
        var beforeHandover = EVENT.minusNanos(1_000);
        history(beforeHandover, previous, next);
        assertEquals(List.of(tenant), lookup(beforeHandover).tenantUserIds());
        history(next.occupiedAt(), previous, next);
        assertEquals(List.of(nextTenant), lookup(next.occupiedAt()).tenantUserIds());
        history(beforeHandover, previous, next);
        assertEquals(List.of(tenant), lookup(beforeHandover).tenantUserIds());
    }

    @Test
    void exactHandoverAndEventBeforeReleaseExcludeStillActiveContract() {
        var occupancy = candidate(room, tenant, EVENT.minusSeconds(60), null);
        local(occupancy, ContractStatus.ACTIVE, EVENT, true);
        history(EVENT, occupancy);
        assertEquals(List.of(), lookup(EVENT).tenantUserIds());
        Instant later = EVENT.plusSeconds(5);
        history(later, occupancy);
        assertEquals(List.of(), lookup(later).tenantUserIds());
    }

    @Test
    void releasedContractUsesHandoverForEventBetweenHandoverAndRelease() {
        var occupancy = candidate(room, tenant, EVENT.minusSeconds(60), EVENT.plusSeconds(60));
        local(occupancy, ContractStatus.ENDED, EVENT.minusSeconds(1), true);
        history(EVENT, occupancy);
        assertEquals(List.of(), lookup(EVENT).tenantUserIds());
    }

    @Test
    void deduplicatesAuthUserAcrossRoomsAndExcludesFutureTenant() {
        var first = candidate(room, tenant, EVENT.minusSeconds(2), null);
        var second = candidate(randomUUID(), tenant, EVENT.minusSeconds(1), null);
        var future = candidate(randomUUID(), randomUUID(), EVENT.plusSeconds(1), null);
        local(first, ContractStatus.ACTIVE, null, true);
        local(second, ContractStatus.ACTIVE, null, true);
        local(future, ContractStatus.ACTIVE, null, true);
        history(EVENT, first, second, future);
        assertEquals(List.of(tenant), lookup(EVENT).tenantUserIds());
    }

    @Test
    void verifiedEmptyDoesNotLookUpRentalHoldsOrCurrentRooms() {
        // The mock OCCUPY ledger omits a held room for which no OCCUPY has occurred.
        history(EVENT);
        assertEquals(List.of(), lookup(EVENT).tenantUserIds());
        verifyNoInteractions(contracts, activations, checkouts);
    }

    @Test
    void matchingPendingIntentAndDurablePropertyOccupyCanResolveWithoutLocalAck() {
        var occupancy = candidate(room, tenant, EVENT.minusSeconds(1), null);
        local(occupancy, ContractStatus.DRAFT, null, false);
        history(EVENT, occupancy);
        assertEquals(List.of(tenant), lookup(EVENT).tenantUserIds());
        verify(activations).findIntent(occupancy.contractId());
        verifyNoMoreInteractions(activations);
    }

    @Test
    void missingLocalIdentityEvidenceFailsClosedWithoutPartialRecipients() {
        var valid = new Occupancy(randomUUID(), new UUID(0, 1), property, room, tenant, EVENT, null);
        var legacy = new Occupancy(randomUUID(), new UUID(0, 2), property, randomUUID(), randomUUID(), EVENT, null);
        local(valid, ContractStatus.ACTIVE, null, true);
        local(legacy, ContractStatus.ACTIVE, null, true);
        when(activations.findIntent(legacy.contractId())).thenReturn(Optional.empty());
        history(EVENT, valid, legacy);
        assertStatus(HttpStatus.CONFLICT);
        verify(checkouts).findByContract_Id(valid.contractId());
    }

    @Test
    void legacyCheckoutAndEndedWithoutCheckoutFailClosed() {
        var occupancy = candidate(room, tenant, EVENT.minusSeconds(1), null);
        local(occupancy, ContractStatus.ENDED, null, true);
        history(EVENT, occupancy);
        assertStatus(HttpStatus.CONFLICT);
        when(checkouts.findByContract_Id(occupancy.contractId())).thenReturn(Optional.of(new CheckoutSettlement()));
        assertStatus(HttpStatus.CONFLICT);
    }

    @Test
    void mismatchedTenantAndAckTimeFailClosed() {
        var occupancy = candidate(room, tenant, EVENT, null);
        local(occupancy, ContractStatus.ACTIVE, null, true);
        history(EVENT, new Occupancy(occupancy.occupancyId(), occupancy.contractId(), property, room, randomUUID(),
                EVENT, null));
        assertStatus(HttpStatus.CONFLICT);
        history(EVENT, new Occupancy(occupancy.occupancyId(), occupancy.contractId(), property, room, tenant,
                EVENT.minusNanos(1_000), null));
        assertStatus(HttpStatus.CONFLICT);
    }

    @Test
    void pendingIntentWithChangedContractVersionIsUnverifiable() {
        var occupancy = candidate(room, tenant, EVENT, null);
        var contract = local(occupancy, ContractStatus.DRAFT, null, false);
        when(contract.getVersion()).thenReturn(2L);
        history(EVENT, occupancy);
        assertStatus(HttpStatus.CONFLICT);
    }

    @Test
    void overlappingRoomOccupanciesAreUnverifiable() {
        var first = candidate(room, tenant, EVENT, null);
        var second = candidate(room, randomUUID(), EVENT, null);
        local(first, ContractStatus.ACTIVE, null, true);
        local(second, ContractStatus.ACTIVE, null, true);
        history(EVENT, first, second);
        assertStatus(HttpStatus.CONFLICT);
    }

    @Test
    void duplicateOccupancyOrContractIdentityIsRejectedBeforeRentalRead() {
        var occupancy = candidate(room, tenant, EVENT, null);
        history(EVENT, occupancy, occupancy);
        assertStatus(HttpStatus.CONFLICT);
        history(EVENT, occupancy,
                new Occupancy(randomUUID(), occupancy.contractId(), property, room, tenant, EVENT, null));
        assertStatus(HttpStatus.CONFLICT);
        verifyNoInteractions(contracts);
    }

    @Test
    void verifiesCoverageIdentityAndEchoBeforeRentalRead() {
        reply = new Reply(200, envelope(property, EVENT, EVENT, "[]"));
        assertEquals(List.of(), lookup(EVENT).tenantUserIds());
        reply = new Reply(200, envelope(property, EVENT, EVENT.plusNanos(1), "[]"));
        assertStatus(HttpStatus.CONFLICT);
        reply = new Reply(200, envelope(randomUUID(), EVENT, EVENT, "[]"));
        assertStatus(HttpStatus.CONFLICT);
        reply = new Reply(200, envelope(property, EVENT.plusNanos(1), EVENT, "[]"));
        assertStatus(HttpStatus.CONFLICT);
        verifyNoInteractions(contracts);
    }

    @Test
    void rejectsMissingAndMalformedFieldsAndAmbiguousJson() {
        String valid = envelope(property, EVENT, EVENT, "[]");
        for (String invalid : List.of("", "{", "null", "{}", valid + " {}", valid.replace("[]", "null"),
                valid.replace("\"coverageFrom\"", "\"unrecognized\""),
                valid.replace("\"candidateOccupancies\"", "\"coverageFrom\":null,\"candidateOccupancies\""))) {
            reply = new Reply(200, invalid);
            assertStatus(HttpStatus.CONFLICT);
        }
        verifyNoInteractions(contracts);
    }

    @Test
    void rejectsMalformedCandidateAndReleaseBeforeOccupy() {
        var occupancy = candidate(room, tenant, EVENT, EVENT.minusNanos(1));
        history(EVENT, occupancy);
        assertStatus(HttpStatus.CONFLICT);
        history(EVENT, candidate(room, tenant, EVENT, null));
        reply = new Reply(200, reply.body().replace("\"" + tenant + "\"", "123"));
        assertStatus(HttpStatus.CONFLICT);
        history(EVENT, candidate(room, tenant, EVENT, null));
        reply = new Reply(200, reply.body().replace("\"roomId\"", "\"other\""));
        assertStatus(HttpStatus.CONFLICT);
        verifyNoInteractions(contracts);
    }

    @Test
    void mapsPropertyIncompleteCoverageAndUnavailableSeparately() {
        reply = new Reply(409, "{\"code\":\"HISTORY_COVERAGE_INCOMPLETE\"}");
        assertStatus(HttpStatus.CONFLICT);
        reply = new Reply(503, "");
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE);
        verifyNoInteractions(contracts);
    }

    @Test
    void propertyTimeoutFailsClosed() {
        reply = null; // The fixture accepts the request without sending a response.
        assertStatus(HttpStatus.SERVICE_UNAVAILABLE);
        verifyNoInteractions(contracts, activations, checkouts);
    }

    @Test
    void invalidEventAndVietnamDateMismatchNeverCallProperty() {
        for (String value : List.of("", "2026-12-14", "2026-12-15T00:00:00+07:00",
                "2026-12-14T16:59:59.999999Z")) {
            var error = assertThrows(ResponseStatusException.class,
                    () -> controller.getRecipients(property, VIETNAM_DATE, value));
            assertEquals(HttpStatus.BAD_REQUEST, error.getStatusCode());
        }
        assertTrue(requests.isEmpty());
    }

    private void capture(HttpExchange exchange) throws IOException {
        requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                exchange.getRequestHeaders().getFirst("Authorization"),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
    }

    private static void respond(HttpExchange exchange, Reply response) throws IOException {
        if (response == null) {
            return;
        }
        try (exchange) {
            byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(response.status(), body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private void history(Instant occurredAt, Occupancy... candidates) {
        reply = new Reply(200, envelope(property, occurredAt, EVENT.minusSeconds(3600),
                json.writeValueAsString(candidates)));
    }

    private static String envelope(UUID property, Instant occurredAt, Instant coverage, String candidates) {
        return """
                {"propertyId":"%s","occurredAt":"%s","coverageFrom":"%s","candidateOccupancies":%s}
                """.formatted(property, occurredAt, coverage, candidates);
    }

    private Occupancy candidate(UUID room, UUID tenant, Instant occupiedAt, Instant releasedAt) {
        return new Occupancy(randomUUID(), randomUUID(), property, room, tenant, occupiedAt, releasedAt);
    }

    private RentalContract local(Occupancy occupancy, ContractStatus status, Instant handover, boolean acknowledged) {
        var contract = mock(RentalContract.class);
        var profile = new TenantProfile();
        profile.setUserId(occupancy.tenantUserId());
        when(contract.getStatus()).thenReturn(status);
        when(contract.getRoomId()).thenReturn(occupancy.roomId());
        when(contract.getVersion()).thenReturn(1L);
        when(contract.getTenantProfile()).thenReturn(profile);
        when(contracts.findByIdForHistoricalRecipient(occupancy.contractId())).thenReturn(Optional.of(contract));
        var request = new PropertyOccupyRequest(randomUUID(), occupancy.contractId(), occupancy.propertyId(),
                occupancy.occupancyId(), occupancy.tenantUserId(), null);
        when(activations.findIntent(occupancy.contractId())).thenReturn(Optional.of(
                new RentalPropertyActivationService.ActivationIntent(occupancy.roomId(), request, 1L,
                        acknowledged ? "ACKNOWLEDGED" : "PENDING", acknowledged ? occupancy.occupiedAt() : null)));
        if (handover != null) {
            var settlement = new CheckoutSettlement();
            settlement.confirmHandover(handover);
            when(checkouts.findByContract_Id(occupancy.contractId())).thenReturn(Optional.of(settlement));
        }
        return contract;
    }

    private InternalTenantRecipientController.TenantRecipientResponse lookup(Instant event) {
        return controller.getRecipients(property, VIETNAM_DATE, event.toString()).getBody();
    }

    private void assertStatus(HttpStatus expected) {
        assertEquals(expected, assertThrows(ResponseStatusException.class, () -> lookup(EVENT)).getStatusCode());
    }

    private record Request(String method, String path, String authorization, String body) {}
    private record Reply(int status, String body) {}
}
