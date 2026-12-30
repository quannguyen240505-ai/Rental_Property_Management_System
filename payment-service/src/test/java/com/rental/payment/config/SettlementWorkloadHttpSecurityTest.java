package com.rental.payment.config;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.rental.payment.controller.RoomHoldDepositInternalController;
import com.rental.payment.service.SettlementDepositEvidenceService;
import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SettlementWorkloadHttpSecurityTest {

    private static final String PATH =
            "/internal/settlements/11111111-1111-4111-8111-111111111111/payment-verification";

    private static final UUID HOLD = UUID.randomUUID();
    private static final String APPROVAL = "/internal/room-holds/" + HOLD + "/deposit-approval";
    private static final String CLIENT = "property-payment-hold-approval";
    private static final String SCOPE = "payment.room-hold-deposits.read";
    private static final String ISSUER = "https://workload.test.invalid";
    private RSAKey key;
    private HttpServer jwks;
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("test-payment-workload").generate();
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/oauth2/jwks", exchange -> {
            try (exchange) {
                var bytes = new JWKSet(key.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        jwks.start();
    }

    private void startContext(boolean settlement, boolean approval) {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());

        context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("payment-workload-test", Map.of(
                        "payment.workload.internal-enabled", settlement,
                        "WORKLOAD_PAYMENT_HOLD_APPROVAL_ENABLED", approval,
                        "payment.workload.issuer", ISSUER,
                        "payment.workload.jwks-url",
                        "http://127.0.0.1:" + jwks.getAddress().getPort() + "/oauth2/jwks"
                ))
        );

        context.register(TestConfig.class);
        context.refresh();

        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean(FilterChainProxy.class))
                .build();
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
        if (jwks != null) jwks.stop(0);
    }

    @Test
    void missingBearerReturns401() throws Exception {
        startContext(true, false);
        mvc.perform(get(PATH))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("WWW-Authenticate"));
    }

    @Test
    void invalidBearerReturns401() throws Exception {
        startContext(true, false);
        mvc.perform(get(PATH)
                        .header("Authorization", "Bearer invalid-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("WWW-Authenticate"));
    }

    @Test
    void forgedInternalHeadersCannotReplaceWorkloadToken() throws Exception {
        startContext(true, false);
        mvc.perform(get(PATH)
                        .header("X-Service-Key", "fake-service-key")
                        .header("X-User-Role", "OWNER")
                        .header("X-User-Id",
                                "22222222-2222-4222-8222-222222222222"))
                .andExpect(status().isUnauthorized());
    }

    @Test void onlyApprovalClientWithItsScopeCanReadHoldEvidence() throws Exception {
        startContext(false, true);
        var service = context.getBean(SettlementDepositEvidenceService.class);
        mvc.perform(get(APPROVAL)).andExpect(status().isUnauthorized());
        mvc.perform(get(APPROVAL).header("Authorization", "Bearer invalid-token"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(APPROVAL).header("Authorization", bearer(CLIENT, SCOPE, "property-service")))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(APPROVAL).header("Authorization", bearer(CLIENT, "payment.deposits.read", "payment-service")))
                .andExpect(status().isForbidden());
        mvc.perform(get(APPROVAL).header("Authorization", bearer("billing-settlement-payment", SCOPE, "payment-service")))
                .andExpect(status().isForbidden());
        mvc.perform(post(APPROVAL).header("Authorization", bearer(CLIENT, SCOPE, "payment-service")))
                .andExpect(status().isForbidden());
        mvc.perform(get(PATH).header("Authorization",
                        bearer("rental-payment-settlement", "payment.settlements.read", "payment-service")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);

        when(service.forHoldApproval(HOLD)).thenReturn(new SettlementDepositEvidenceService.HoldApprovalEvidence(
                UUID.randomUUID(), "DC-test", HOLD, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                1L, "OWNER_VERIFIED", true, SettlementDepositEvidenceService.HoldReason.ELIGIBLE));
        mvc.perform(get(APPROVAL).header("Authorization", bearer(CLIENT, SCOPE, "payment-service")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.holdId").value(HOLD.toString()))
                .andExpect(jsonPath("$.eligible").value(true));
        verify(context.getBean(RoomHoldDepositInternalController.class)).approvalEvidence(HOLD);
        verify(service).forHoldApproval(HOLD);
    }

    @Test void enablingSettlementDoesNotEnableHoldApproval() throws Exception {
        startContext(true, false);
        mvc.perform(get(APPROVAL).header("Authorization", bearer(CLIENT, SCOPE, "payment-service")))
                .andExpect(status().isForbidden());
        verifyNoInteractions(context.getBean(SettlementDepositEvidenceService.class));
    }

    @Test void rejectsSignatureFromUntrustedKeyWithKnownKeyIdBeforeController() throws Exception {
        startContext(false, true);
        var otherKey = new RSAKeyGenerator(2048).keyID(key.getKeyID()).generate();
        Instant now = Instant.now();
        assertAuthenticationRejected(bearer(CLIENT, SCOPE, "payment-service", ISSUER,
                now, now.plusSeconds(300), otherKey));
    }

    @Test void rejectsWrongIssuerBeforeController() throws Exception {
        startContext(false, true);
        Instant now = Instant.now();
        assertAuthenticationRejected(bearer(CLIENT, SCOPE, "payment-service", "https://other.test.invalid",
                now, now.plusSeconds(300), key));
    }

    @Test void rejectsExpiredTokenBeyondClockSkewBeforeController() throws Exception {
        startContext(false, true);
        Instant now = Instant.now();
        assertAuthenticationRejected(bearer(CLIENT, SCOPE, "payment-service", ISSUER,
                now.minusSeconds(360), now.minusSeconds(60), key));
    }

    private void assertAuthenticationRejected(String token) throws Exception {
        mvc.perform(get(APPROVAL).header("Authorization", token))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", org.hamcrest.Matchers.startsWith("Bearer")));
        verifyNoInteractions(context.getBean(RoomHoldDepositInternalController.class),
                context.getBean(SettlementDepositEvidenceService.class));
    }

    private String bearer(String client, String scope, String audience) throws Exception {
        Instant now = Instant.now();
        return bearer(client, scope, audience, ISSUER, now, now.plusSeconds(300), key);
    }

    private String bearer(String client, String scope, String audience, String issuer,
                          Instant issuedAt, Instant expiresAt, RSAKey signer) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject(client)
                .claim("client_id", client).claim("scope", scope).jwtID(UUID.randomUUID().toString())
                .issueTime(Date.from(issuedAt)).expirationTime(Date.from(expiresAt)).build();
        var jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID())
                .type(new JOSEObjectType("at+jwt")).build(), claims);
        jwt.sign(new RSASSASigner(signer));
        return "Bearer " + jwt.serialize();
    }

    @Configuration
    @EnableWebSecurity
    @EnableWebMvc
    @Import(SettlementWorkloadSecurityConfig.class)
    static class TestConfig {
        @Bean RoomHoldDepositInternalController approvalController(SettlementDepositEvidenceService deposits) {
            return spy(new RoomHoldDepositInternalController(deposits));
        }

        @Bean SettlementDepositEvidenceService depositEvidence() {
            return mock(SettlementDepositEvidenceService.class);
        }
    }
}