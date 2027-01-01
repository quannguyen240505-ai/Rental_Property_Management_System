package com.rental.property.auth;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.rental.property.auth.dto.TokenIntrospectionResponse;
import com.rental.property.controller.InternalPropertyRoomLookupController;
import com.rental.property.controller.RoomSearchSnapshotController;
import com.rental.property.controller.PublicRoomSearchController;
import com.rental.property.controller.PublicRoomController;
import com.rental.property.dto.request.RoomSearchRequest;
import com.rental.property.dto.response.RoomSearchResponse;
import com.rental.property.service.RoomSearchSnapshotService;
import com.rental.property.service.RoomSearchService;
import com.rental.property.service.RoomService;
import com.rental.property.controller.InternalRoomLifecycleController;
import com.rental.property.controller.InternalPricingController;
import com.rental.property.controller.InternalPropertyOccupancyHistoryController;
import com.rental.property.dto.PricingContract;
import com.rental.property.service.PricingPolicyService;
import java.time.LocalDate;
import com.rental.property.service.RoomLifecycleService;
import com.rental.property.dto.request.OccupyRoomRequest;
import com.rental.property.dto.request.ReleaseRoomRequest;
import com.rental.property.dto.response.RoomLifecycleAck;
import com.rental.property.entity.RoomStatus;
import com.rental.property.service.PropertyRoomLookupService;
import com.rental.property.service.PropertyOccupancyHistoryService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {InternalPropertyRoomLookupController.class, InternalRoomLifecycleController.class, InternalPricingController.class, InternalPropertyOccupancyHistoryController.class, RoomSearchSnapshotController.class, PublicRoomSearchController.class, PublicRoomController.class, PropertyRoomLookupSecurityTest.LegacyProbe.class})
@Import({PropertyWorkloadSecurityConfig.class, PropertyApiSecurityConfig.class, PropertyApiSecurityInterceptor.class, PropertyRoomLookupSecurityTest.LegacyProbe.class})
class PropertyRoomLookupSecurityTest {
    static final String ISSUER = "http://127.0.0.1:8081";
    static final String CLIENT = "rental-property-lookup";
    static final String AUDIENCE = "property-service";
    static final String SCOPE = "property.rooms.read";
    static final KeyPair TRUSTED = rsa();
    static final HttpServer JWKS = startJwks();
    final UUID propertyId = UUID.randomUUID();
    @Autowired MockMvc mvc;
    @MockitoBean PropertyRoomLookupService lookup;
    @MockitoBean RoomLifecycleService lifecycle;
    @MockitoBean PricingPolicyService pricing;
    @MockitoBean PropertyOccupancyHistoryService occupancyHistory;
    @MockitoBean AuthIntrospectionClient introspection;
    @MockitoBean RoomSearchSnapshotService snapshots;
    @MockitoBean RoomSearchService search;
    @MockitoBean RoomService rooms;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry r) {
        r.add("WORKLOAD_PROPERTY_INTERNAL_ENABLED", () -> "true");
        r.add("WORKLOAD_PROPERTY_LIFECYCLE_ENABLED", () -> "true");
        r.add("WORKLOAD_PROPERTY_ISSUER", () -> ISSUER);
        r.add("WORKLOAD_PROPERTY_JWKS_URL", () -> "http://127.0.0.1:" + JWKS.getAddress().getPort() + "/oauth2/jwks");
    }
    @AfterAll static void stop() { JWKS.stop(0); }
    private static KeyPair rsa() {
        try { var g = KeyPairGenerator.getInstance("RSA"); g.initialize(2048); return g.generateKeyPair(); }
        catch (Exception ex) { throw new IllegalStateException(ex); }
    }
    private static HttpServer startJwks() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var jwk = new RSAKey.Builder((RSAPublicKey) TRUSTED.getPublic()).keyID("qa-key").build();
            byte[] body = new JWKSet(jwk).toString().getBytes(StandardCharsets.UTF_8);
            server.createContext("/oauth2/jwks", exchange -> {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (var out = exchange.getResponseBody()) { out.write(body); }
            });
            server.start(); return server;
        } catch (Exception ex) { throw new IllegalStateException(ex); }
    }
    String path() { return "/internal/properties/" + propertyId + "/room-ids"; }
    String token(String issuer, List<String> aud, String sub, String client, String scope,
                 String typ, String kid, Instant iat, Instant exp, KeyPair key, boolean roles) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer(issuer).audience(aud).subject(sub)
                .claim("client_id", client).claim("scope", scope).jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(iat)).expirationTime(Date.from(exp));
        if (roles) claims.claim("roles", List.of("OWNER"));
        var header = new JWSHeader.Builder(JWSAlgorithm.RS256).type(new JOSEObjectType(typ));
        if (kid != null) header.keyID(kid);
        var jwt = new SignedJWT(header.build(), claims.build());
        jwt.sign(new RSASSASigner((RSAPrivateKey) key.getPrivate()));
        return "Bearer " + jwt.serialize();
    }
    String token(String client, String scope, List<String> aud) throws Exception {
        var now = Instant.now();
        return token(ISSUER, aud, client, client, scope, "at+jwt", "qa-key", now, now.plusSeconds(300), TRUSTED, false);
    }
    String good() throws Exception { return token(CLIENT, SCOPE, List.of(AUDIENCE)); }
    String historyPath() { return "/internal/properties/" + propertyId + "/occupancy-history"; }
    String historyToken() throws Exception { return token(CLIENT, "property.occupancy-history.read", List.of(AUDIENCE)); }
    @Test void roomSnapshotOnlyAcceptsItsExactWorkload() throws Exception {
        String route = RoomSearchSnapshotController.PATH;
        String scope = "property.rooms.search-snapshot.read";
        String client = "ai-property-room-sync";
        mvc.perform(get(route)).andExpect(status().isUnauthorized());
        mvc.perform(get(route).header("X-Service-Key", "legacy-fixture")).andExpect(status().isUnauthorized());
        mvc.perform(get(route).header("Authorization", token(client, scope, List.of("ai-service"))))
                .andExpect(status().isUnauthorized());
        for (String bearer : List.of(token(client, "property.rooms.read", List.of(AUDIENCE)),
                token("other-workload", scope, List.of(AUDIENCE)),
                token(client, scope + " property.rooms.read", List.of(AUDIENCE)))) {
            mvc.perform(get(route).header("Authorization", bearer)).andExpect(status().isForbidden());
        }
        var now = Instant.now();
        String userBearer = token(ISSUER, List.of(AUDIENCE), client, client, scope, "JWT", "qa-key",
                now, now.plusSeconds(300), TRUSTED, true);
        mvc.perform(get(route).header("Authorization", userBearer)).andExpect(status().isUnauthorized());
        verifyNoInteractions(snapshots);
        when(snapshots.snapshot()).thenReturn("{\"rooms\":[]}".getBytes(StandardCharsets.UTF_8));
        mvc.perform(get(route).header("Authorization", token(client, scope, List.of(AUDIENCE))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.rooms").isArray());
        mvc.perform(post(route).header("Authorization", token(client, scope, List.of(AUDIENCE))))
                .andExpect(status().isForbidden());
        verify(snapshots).snapshot();
    }

    @Test void publicSearchAndDetailRemainAnonymousAndRejectInvalidParameters() throws Exception {
        when(search.search(any(RoomSearchRequest.class))).thenReturn(new RoomSearchResponse(
                List.of(), 0, 12, 0, 0, RoomSearchResponse.Mode.BROWSE, false));
        String searchPath = "/api/public/rooms/search";
        mvc.perform(get(searchPath)).andExpect(status().isOk())
                .andExpect(jsonPath("$.searchMode").value("BROWSE")).andExpect(jsonPath("$.reranked").value(false));
        mvc.perform(get("/api/public/rooms/properties")).andExpect(status().isOk());
        mvc.perform(get("/api/public/rooms/" + UUID.randomUUID())).andExpect(status().isOk());
        for (var invalid : List.of(java.util.Map.entry("q", "🛏".repeat(201)),
                java.util.Map.entry("propertyId", "1-1-1-1-1"), java.util.Map.entry("maxRent", "-1"),
                java.util.Map.entry("minArea", "Infinity"), java.util.Map.entry("sort", "unknown"),
                java.util.Map.entry("page", "-1"), java.util.Map.entry("size", "51"))) {
            mvc.perform(get(searchPath).param(invalid.getKey(), invalid.getValue()))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ROOM_SEARCH"));
        }
        verify(search, times(1)).search(any(RoomSearchRequest.class));
    }

    @Test void occupancyHistoryRequiresExactWorkloadClientScopeAndMethod() throws Exception {
        String at = "2026-12-01T10:00:00Z";
        mvc.perform(get(historyPath()).param("occurredAt", at)).andExpect(status().isUnauthorized());
        for (String bearer : List.of(good(), token("other", "property.occupancy-history.read", List.of(AUDIENCE)),
                token(CLIENT, "wrong.scope", List.of(AUDIENCE))))
            mvc.perform(get(historyPath()).param("occurredAt", at).header("Authorization", bearer))
                    .andExpect(status().isForbidden());
        mvc.perform(post(historyPath()).header("Authorization", historyToken())).andExpect(status().isForbidden());
        mvc.perform(get(historyPath()).param("occurredAt", at).header("Authorization", historyToken()))
                .andExpect(status().isOk());
        verify(occupancyHistory).read(propertyId, Instant.parse(at));
    }
    @Test void occupancyHistoryRejectsNonUtcAndWrongAudience() throws Exception {
        mvc.perform(get(historyPath()).param("occurredAt", "2026-12-01T17:00:00+07:00")
                .header("Authorization", historyToken())).andExpect(status().isBadRequest());
        mvc.perform(get(historyPath()).param("occurredAt", "invalid")
                .header("Authorization", historyToken())).andExpect(status().isBadRequest());
        mvc.perform(get(historyPath()).param("occurredAt", "2026-12-01T10:00:00Z")
                .header("Authorization", token(CLIENT, "property.occupancy-history.read", List.of("billing-service"))))
                .andExpect(status().isUnauthorized());
    }
    @Test void occupancyHistoryRejectsShortenedAndMalformedUuid() throws Exception {
        for (String id : List.of("1-1-1-1-1", "not-a-uuid")) {
            mvc.perform(get("/internal/properties/" + id + "/occupancy-history")
                    .param("occurredAt", "2026-12-01T10:00:00Z")
                    .header("Authorization", historyToken()))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(occupancyHistory);
    }

    @Test void occupancyHistoryRejectsAdditionalAndDuplicateScopes() throws Exception {
        for (String scope : List.of(
                "property.occupancy-history.read property.rooms.read",
                "property.rooms.read property.occupancy-history.read",
                "property.occupancy-history.read property.occupancy-history.read")) {
            mvc.perform(get(historyPath())
                    .param("occurredAt", "2026-12-01T10:00:00Z")
                    .header("Authorization", token(CLIENT, scope, List.of(AUDIENCE))))
                    .andExpect(status().isForbidden());
        }
        verifyNoInteractions(occupancyHistory);
    }

    @Test void occupancyHistoryAcceptsCanonicalUppercaseUuid() throws Exception {
        Instant at = Instant.parse("2026-12-01T10:00:00Z");
        when(occupancyHistory.read(propertyId, at)).thenReturn(
                new PropertyOccupancyHistoryService.Response(
                        propertyId, at, at.minusSeconds(60), List.of()));

        mvc.perform(get("/internal/properties/"
                        + propertyId.toString().toUpperCase(java.util.Locale.ROOT)
                        + "/occupancy-history")
                .param("occurredAt", at.toString())
                .header("Authorization", historyToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.propertyId").value(propertyId.toString()))
                .andExpect(jsonPath("$.candidateOccupancies.length()").value(0));

        verify(occupancyHistory).read(propertyId, at);
    }

    String pricingPath() { return "/internal/properties/" + propertyId + "/pricing"; }
    String pricingToken() throws Exception { return token("rental-property-pricing", "property.pricing.read", List.of(AUDIENCE)); }
    @Test void pricingSignedReadUsesExistingResponse() throws Exception {
        var from = LocalDate.of(2027, 1, 1); var to = from.plusDays(1);
        var response = new PricingContract.Response(propertyId, "VND", List.of());
        when(pricing.read(propertyId, from, to)).thenReturn(response);
        mvc.perform(get(pricingPath()).param("from", from.toString()).param("to", to.toString())
                .header("Authorization", pricingToken())).andExpect(status().isOk())
                .andExpect(jsonPath("$.propertyId").value(propertyId.toString()))
                .andExpect(jsonPath("$.currency").value("VND"))
                .andExpect(jsonPath("$.policies.length()").value(0));
        verify(pricing).read(propertyId, from, to); verifyNoInteractions(introspection);
    }
    @Test void pricingRejectsWrongIdentityAndBadTokens() throws Exception {
        var route = get(pricingPath()).param("from", "2027-01-01").param("to", "2027-01-02");
        mvc.perform(route).andExpect(status().isUnauthorized());
        mvc.perform(get(pricingPath()).param("from", "2027-01-01").param("to", "2027-01-02")
                .header("Authorization", "Bearer invalid.jwt.value")).andExpect(status().isUnauthorized());
        for (var bearer : List.of(token("other", "property.pricing.read", List.of(AUDIENCE)),
                token("rental-property-pricing", "other.scope", List.of(AUDIENCE)), good())) {
            mvc.perform(get(pricingPath()).param("from", "2027-01-01").param("to", "2027-01-02")
                    .header("Authorization", bearer)).andExpect(status().isForbidden());
        }
        for (var bearer : List.of(token("rental-property-pricing", "property.pricing.read", List.of("billing-service")),
                token("wrong-issuer", List.of(AUDIENCE), "rental-property-pricing", "rental-property-pricing",
                        "property.pricing.read", "at+jwt", "qa-key", Instant.now(), Instant.now().plusSeconds(300), TRUSTED, false),
                token(ISSUER, List.of(AUDIENCE), "rental-property-pricing", "rental-property-pricing",
                        "property.pricing.read", "at+jwt", "qa-key", Instant.now(), Instant.now().plusSeconds(300), rsa(), false))) {
            mvc.perform(get(pricingPath()).param("from", "2027-01-01").param("to", "2027-01-02")
                    .header("Authorization", bearer)).andExpect(status().isUnauthorized());
        }
        verifyNoInteractions(pricing, introspection);
    }
    @Test void pricingOnlyAllowsListedGet() throws Exception {
        mvc.perform(post(pricingPath()).header("Authorization", pricingToken())).andExpect(status().isForbidden());
        mvc.perform(get("/internal/properties/" + propertyId + "/other")
                .header("Authorization", pricingToken())).andExpect(status().isForbidden());
        verifyNoInteractions(pricing, introspection);
    }
    @Test void pricingInvalidBindingAndMissingProperty() throws Exception {
        String bearer = pricingToken();
        mvc.perform(get("/internal/properties/bad/pricing").param("from", "2027-01-01").param("to", "2027-01-02")
                .header("Authorization", bearer)).andExpect(status().isBadRequest());
        mvc.perform(get(pricingPath()).param("from", "bad").param("to", "2027-01-02")
                .header("Authorization", bearer)).andExpect(status().isBadRequest());
        mvc.perform(get(pricingPath()).param("to", "2027-01-02")
                .header("Authorization", bearer)).andExpect(status().isBadRequest());
        mvc.perform(get(pricingPath()).param("from", "2027-01-01")
                .header("Authorization", bearer)).andExpect(status().isBadRequest());
        var from = LocalDate.of(2027, 1, 1);
        when(pricing.read(propertyId, from, from)).thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "from must be before to"));
        mvc.perform(get(pricingPath()).param("from", from.toString()).param("to", from.toString())
                .header("Authorization", bearer)).andExpect(status().isBadRequest());
        when(pricing.read(propertyId, from, from.minusDays(1))).thenThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "from must be before to"));
        mvc.perform(get(pricingPath()).param("from", from.toString()).param("to", from.minusDays(1).toString())
                .header("Authorization", bearer)).andExpect(status().isBadRequest());
        when(pricing.read(propertyId, from, from.plusDays(1))).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "Property not found"));
        mvc.perform(get(pricingPath()).param("from", from.toString()).param("to", from.plusDays(1).toString())
                .header("Authorization", bearer)).andExpect(status().isNotFound());
    }
    void unauthorized(String bearer) throws Exception {
        mvc.perform(get(path()).header("Authorization", bearer)).andExpect(status().isUnauthorized());
        verifyNoInteractions(lookup, introspection);
    }
    @Test void validSignedJwtReturnsUuidArray() throws Exception {
        UUID room = UUID.randomUUID(); when(lookup.findRoomIds(propertyId)).thenReturn(List.of(room));
        mvc.perform(get(path()).header("Authorization", good())).andExpect(status().isOk())
                .andExpect(jsonPath("$[0]").value(room.toString())).andExpect(jsonPath("$.length()").value(1));
        verify(lookup).findRoomIds(propertyId); verifyNoInteractions(introspection);
    }
    @Test void existingEmptyProperty() throws Exception {
        when(lookup.findRoomIds(propertyId)).thenReturn(List.of());
        mvc.perform(get(path()).header("Authorization", good())).andExpect(status().isOk()).andExpect(content().json("[]"));
    }
    @Test void missingProperty() throws Exception {
        when(lookup.findRoomIds(propertyId)).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND));
        mvc.perform(get(path()).header("Authorization", good())).andExpect(status().isNotFound());
    }
    @Test void malformedPropertyId() throws Exception {
        mvc.perform(get("/internal/properties/not-a-uuid/room-ids").header("Authorization", good())).andExpect(status().isBadRequest());
        verifyNoInteractions(lookup);
    }
    @Test void noCredentialsOrLegacyHeadersCannotAuthorize() throws Exception {
        mvc.perform(get(path())).andExpect(status().isUnauthorized());
        mvc.perform(get(path()).header("X-Service-Key", "test-only").header("X-User-Role", "OWNER"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(lookup, introspection);
    }
    @Test void malformedBearerRejected() throws Exception { unauthorized("Bearer invalid.jwt.value"); }
    @Test void userHs256RejectedEvenWithForgedWorkloadClaims() throws Exception {
        var now = Instant.now();
        var claims = new JWTClaimsSet.Builder().issuer(ISSUER).audience(AUDIENCE).subject(CLIENT)
                .claim("client_id", CLIENT).claim("scope", SCOPE).jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300))).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256)
                .type(new JOSEObjectType("at+jwt")).keyID("qa-key").build(), claims);
        jwt.sign(new MACSigner(new byte[32]));
        unauthorized("Bearer " + jwt.serialize());
    }
    @Test void malformedScopeRejected() throws Exception { unauthorized(token(CLIENT, "bad*scope", List.of(AUDIENCE))); }
    @Test void wrongAudienceRejected() throws Exception { unauthorized(token(CLIENT, SCOPE, List.of("billing-service"))); }
    @Test void multiAudienceRejected() throws Exception { unauthorized(token(CLIENT, SCOPE, List.of(AUDIENCE, "billing-service"))); }
    @Test void wrongClientIsForbidden() throws Exception {
        mvc.perform(get(path()).header("Authorization", token("other-client", SCOPE, List.of(AUDIENCE))))
                .andExpect(status().isForbidden()); verifyNoInteractions(lookup, introspection);
    }
    @Test void wrongScopeIsForbidden() throws Exception {
        mvc.perform(get(path()).header("Authorization", token(CLIENT, "auth.owner.read", List.of(AUDIENCE))))
                .andExpect(status().isForbidden()); verifyNoInteractions(lookup, introspection);
    }
    @Test void wrongMethodAndUnlistedPathDenied() throws Exception {
        mvc.perform(post(path()).header("Authorization", good())).andExpect(status().isForbidden());
        mvc.perform(get("/internal").header("Authorization", good())).andExpect(status().isForbidden());
        mvc.perform(get("/internal/other").header("Authorization", good())).andExpect(status().isForbidden());
        verifyNoInteractions(lookup, introspection);
    }
    @Test void badIssuerSignatureTypeKidIdentityAndRolesRejected() throws Exception {
        var t = Instant.now(); var end = t.plusSeconds(300); var aud = List.of(AUDIENCE);
        unauthorized(token("http://wrong-issuer", aud, CLIENT, CLIENT, SCOPE, "at+jwt", "qa-key", t, end, TRUSTED, false));
        unauthorized(token(ISSUER, aud, CLIENT, CLIENT, SCOPE, "at+jwt", "qa-key", t, end, rsa(), false));
        unauthorized(token(ISSUER, aud, CLIENT, CLIENT, SCOPE, "JWT", "qa-key", t, end, TRUSTED, false));
        unauthorized(token(ISSUER, aud, CLIENT, CLIENT, SCOPE, "at+jwt", null, t, end, TRUSTED, false));
        unauthorized(token(ISSUER, aud, CLIENT, CLIENT, SCOPE, "at+jwt", "unknown", t, end, TRUSTED, false));
        unauthorized(token(ISSUER, aud, CLIENT, "other-client", SCOPE, "at+jwt", "qa-key", t, end, TRUSTED, false));
        unauthorized(token(ISSUER, aud, CLIENT, CLIENT, SCOPE, "at+jwt", "qa-key", t, end, TRUSTED, true));
    }
    @Test void expiredFutureIssuedAndExcessiveLifetimeRejected() throws Exception {
        var t = Instant.now(); var aud = List.of(AUDIENCE);
        unauthorized(token(ISSUER, aud, CLIENT, CLIENT, SCOPE, "at+jwt", "qa-key", t.minusSeconds(300), t.minusSeconds(60), TRUSTED, false));
        unauthorized(token(ISSUER, aud, CLIENT, CLIENT, SCOPE, "at+jwt", "qa-key", t.plusSeconds(60), t.plusSeconds(360), TRUSTED, false));
        unauthorized(token(ISSUER, aud, CLIENT, CLIENT, SCOPE, "at+jwt", "qa-key", t, t.plusSeconds(3601), TRUSTED, false));
    }
    @Test void unavailableJwksFailsClosedWithoutValidatingToken() throws Exception {
        var decoder = PropertyWorkloadJwtDecoder.create(ISSUER, AUDIENCE,
                "http://127.0.0.1:" + JWKS.getAddress().getPort() + "/not-a-jwks-endpoint");
        org.junit.jupiter.api.Assertions.assertThrows(org.springframework.security.oauth2.jwt.JwtException.class,
                () -> decoder.decode(good().substring(7)));
    }
    @Test void configurableLifetimeAboveDefaultAccepted() throws Exception {
        var t = Instant.now(); when(lookup.findRoomIds(propertyId)).thenReturn(List.of());
        mvc.perform(get(path()).header("Authorization", token(ISSUER, List.of(AUDIENCE), CLIENT, CLIENT, SCOPE,
                "at+jwt", "qa-key", t, t.plusSeconds(3600), TRUSTED, false))).andExpect(status().isOk());
    }
    @Test void existingApiStillUsesIntrospectionAndPublicProbeRemainsOpen() throws Exception {
        when(introspection.introspectBearerToken("Bearer user-qa")).thenReturn(new TokenIntrospectionResponse(
                true, UUID.randomUUID(), "ownerqa", "OWNER", Instant.now().plusSeconds(300)));
        mvc.perform(get("/api/properties/qa-probe").header("Authorization", "Bearer user-qa")).andExpect(status().isOk());
        verify(introspection).introspectBearerToken("Bearer user-qa");
        mvc.perform(get("/api/public/qa-probe")).andExpect(status().isOk());
        verifyNoMoreInteractions(introspection);
    }
    @Test void lifecycleSignedWriteClientCanOccupyAndRelease() throws Exception {
        UUID room=UUID.randomUUID(), op=UUID.randomUUID(), contract=UUID.randomUUID(), occ=UUID.randomUUID(), tenant=UUID.randomUUID();
        var request=new OccupyRoomRequest(op,contract,propertyId,occ,tenant,null);
        var release=new ReleaseRoomRequest(UUID.randomUUID(),contract,propertyId,occ);
        var mapper=tools.jackson.databind.json.JsonMapper.builder().build();
        String bearer=token("rental-property-lifecycle","property.rooms.write",List.of(AUDIENCE));
        String route="/internal/rooms/"+room;
        when(lifecycle.occupy(room,request)).thenReturn(new RoomLifecycleAck(op,contract,propertyId,room,occ,RoomStatus.OCCUPIED,Instant.now()));
        when(lifecycle.release(room,release)).thenReturn(new RoomLifecycleAck(release.operationId(),contract,propertyId,room,occ,RoomStatus.AVAILABLE,Instant.now()));
        mvc.perform(post(route+"/occupy").header("Authorization",bearer).contentType("application/json").content(mapper.writeValueAsString(request)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.roomStatus").value("OCCUPIED"));
        mvc.perform(post(route+"/release").header("Authorization",bearer).contentType("application/json").content(mapper.writeValueAsString(release)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.roomStatus").value("AVAILABLE"));
        verify(lifecycle).occupy(room,request); verify(lifecycle).release(room,release); verifyNoInteractions(introspection);
    }
    @Test void lifecycleReadClientWrongScopeAndLegacyHeadersAreDenied() throws Exception {
        String route="/internal/rooms/"+UUID.randomUUID()+"/occupy";
        mvc.perform(post(route).header("Authorization",good())).andExpect(status().isForbidden());
        mvc.perform(post(route).header("Authorization",token(CLIENT,"property.rooms.write",List.of(AUDIENCE)))).andExpect(status().isForbidden());
        mvc.perform(post(route).header("Authorization",token("rental-property-lifecycle",SCOPE,List.of(AUDIENCE)))).andExpect(status().isForbidden());
        mvc.perform(post(route).header("X-Service-Key","test-only")).andExpect(status().isUnauthorized());
        mvc.perform(get(path()).header("Authorization",token("rental-property-lifecycle","property.rooms.write",List.of(AUDIENCE)))).andExpect(status().isForbidden());
        verifyNoInteractions(lifecycle,lookup,introspection);
    }
    @RestController
    static class LegacyProbe {
        @GetMapping("/api/properties/qa-probe") String user() { return "user"; }
        @GetMapping("/api/public/qa-probe") String guest() { return "guest"; }
    }
}
