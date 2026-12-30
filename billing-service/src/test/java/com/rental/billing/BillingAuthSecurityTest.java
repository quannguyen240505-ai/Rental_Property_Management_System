package com.rental.billing;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.Map;

import com.sun.net.httpserver.HttpServer;

import com.rental.billing.config.IntegerMoneyConfiguration;
import com.rental.billing.config.SecurityConfig;
import com.rental.billing.controller.MeterReadingController;
import com.rental.billing.repository.UtilityReadingRepository;
import com.rental.billing.repository.UtilityMeterLockRepository;
import com.rental.billing.service.MeterReadingService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.context.annotation.Bean;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.http.converter.HttpMessageConverters;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BillingAuthSecurityTest {

    private static final String KEY =
            "test-only-internal-service-key-1234567890";
    private static final String USER_ID =
            "11111111-1111-4111-8111-111111111111";
    private static final String ROOM_ID =
            "22222222-2222-4222-8222-222222222222";

    private HttpServer authServer;
    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;
    private UtilityReadingRepository repository;
    private UtilityMeterLockRepository meterLocks;

    private volatile CountDownLatch authResponseGate;
    private int authStatus;
    private String authBody;
    private int authCalls;
    private String receivedKey;
    private String receivedBody;
    private String receivedAuthorization;
    private String receivedMethod;

    @BeforeEach
    void setUp() throws Exception {
        authStatus = 200;
        authBody = "{\"active\":false}";
        authCalls = 0;

        authServer = HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);

        authServer.createContext("/internal/auth/introspect", exchange -> {
            authCalls++;
            receivedMethod = exchange.getRequestMethod();
            receivedKey = exchange.getRequestHeaders()
                    .getFirst("X-Service-Key");
            receivedAuthorization = exchange.getRequestHeaders()
                    .getFirst("Authorization");
            receivedBody = new String(
                    exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);

            CountDownLatch gate = authResponseGate;
            if (gate != null) {
                try {
                    gate.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    exchange.close();
                    return;
                }
            }

            byte[] bytes = authBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set(
                    "Content-Type", "application/json");
            exchange.sendResponseHeaders(authStatus, bytes.length);

            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        authServer.start();

        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test-auth", Map.of(
                        "auth.base-url",
                        "http://127.0.0.1:" + authServer.getAddress().getPort(),
                        "auth.service-key", KEY)));
        context.register(TestConfig.class);
        context.refresh();

        repository = context.getBean(UtilityReadingRepository.class);
        meterLocks = context.getBean(UtilityMeterLockRepository.class);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean(FilterChainProxy.class))
                .build();
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
        if (authServer != null) {
            authServer.stop(0);
        }
    }

    @Test
    void missingTokenReturns401WithoutCallingAuthOrRepository()
            throws Exception {
        mvc.perform(get("/api/meter-readings")
                        .param("roomId", ROOM_ID)
                        .param("period", "2026-01"))
                .andExpect(status().isUnauthorized());

        assertEquals(0, authCalls);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void inactiveTokenReturns401BeforeAnyWrite() throws Exception {
        postReading(401);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void invalidServiceKeyReturns503BeforeAnyWrite() throws Exception {
        authStatus = 401;
        authBody = "{\"code\":\"INVALID_SERVICE_KEY\"}";

        postReading(503);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void authServerErrorReturns503BeforeAnyWrite() throws Exception {
        authStatus = 500;

        postReading(503);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void authConnectionFailureReturns503BeforeAnyWrite()
            throws Exception {
        authServer.stop(0);
        authServer = null;

        postReading(503);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void invalidJsonReturns503BeforeAnyWrite() throws Exception {
        authBody = "not-json";

        postReading(503);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void incompleteActiveResponseReturns503BeforeAnyWrite()
            throws Exception {
        authBody = "{\"active\":true}";

        postReading(503);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void deniedStaffPropertyReturns403BeforeAnyWrite() throws Exception {
        activeUser("STAFF");
        org.mockito.Mockito.doThrow(new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.FORBIDDEN))
                .when(context.getBean(com.rental.billing.service.MeterPropertyVerifier.class))
                .verify(ROOM_ID, USER_ID);

        postReading(403);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void ownerCanReadAndAuthReceivesExpectedContract()
            throws Exception {
        activeUser("OWNER");

        when(repository.findByRoomIdAndBillingPeriodOrderByUtilityTypeAsc(
                ROOM_ID, "2026-01")).thenReturn(List.of());

        mvc.perform(get("/api/meter-readings")
                        .header("Authorization", "Bearer test-user-token")
                        .param("roomId", ROOM_ID)
                        .param("period", "2026-01"))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        assertEquals(1, authCalls);
        assertEquals("POST", receivedMethod);
        assertEquals(KEY, receivedKey);
        assertNull(receivedAuthorization);
        assertTrue(receivedBody.contains("\"token\":\"test-user-token\""));

        verify(repository)
                .findByRoomIdAndBillingPeriodOrderByUtilityTypeAsc(
                        ROOM_ID, "2026-01");
    }

    @Test
    void customerReturns403BeforeAnyWrite() throws Exception {
        activeUser("CUSTOMER");

        postReading(403);
        verifyNoInteractions(repository, meterLocks);
    }

    @Test
    void authReadTimeoutReturns503BeforeAnyWrite() throws Exception {
        activeUser("OWNER");

        CountDownLatch gate = new CountDownLatch(1);
        authResponseGate = gate;

        try {
            postReading(503);

            assertEquals(1, authCalls);
            verifyNoInteractions(repository, meterLocks);
        } finally {
            gate.countDown();
        }
    }

    @Test
    void tenantCannotRecordManualMoney() throws Exception {
        activeUser("TENANT");
        mvc.perform(post("/api/invoices/22222222-2222-4222-8222-222222222222/manual-payments")
                .header("Authorization", "Bearer tenant-token")
                .contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(context.getBean(com.rental.billing.service.ManualInvoicePaymentService.class));
    }

    @Test
    void staffCannotRecordManualMoney() throws Exception {
        activeUser("STAFF");
        mvc.perform(post("/api/invoices/22222222-2222-4222-8222-222222222222/manual-payments")
                .header("Authorization", "Bearer staff-token")
                .contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(context.getBean(com.rental.billing.service.ManualInvoicePaymentService.class));
    }

    @Test
    void fractionalVndIsRejectedBeforeCallingManualService() throws Exception {
        activeUser("OWNER");
        mvc.perform(post("/api/invoices/22222222-2222-4222-8222-222222222222/manual-payments")
                .header("Authorization", "Bearer owner-token")
                .contentType("application/json").content("""
                        {"amount":1.5,"paymentMethod":"CASH","reference":"receipt",
                         "idempotencyKey":"33333333-3333-4333-8333-333333333333"}
                        """))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(context.getBean(com.rental.billing.service.ManualInvoicePaymentService.class));
    }

    @Test
    void ownerCannotUseTenantInvoiceList() throws Exception {
        activeUser("OWNER");
        mvc.perform(get("/api/invoices/me").header("Authorization", "Bearer owner-token"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(context.getBean(com.rental.billing.service.InvoiceAccountService.class));
    }

    @Test
    void tenantListForwardsAuthenticatedSubject() throws Exception {
        activeUser("TENANT");
        mvc.perform(get("/api/invoices/me").header("Authorization", "Bearer tenant-token"))
                .andExpect(status().isOk());
        verify(context.getBean(com.rental.billing.service.InvoiceAccountService.class))
                .mine(eq(0),eq(20),argThat(a -> USER_ID.equals(a.getName())));
    }

    @Test
    void extensionReviewRoutesRejectStaff() throws Exception {
        activeUser("STAFF");
        String extensions = "/api/invoices/" + ROOM_ID + "/payment-extensions";
        for (String decision : List.of("approve", "reject")) {
            mvc.perform(post(extensions + "/" + USER_ID + "/" + decision)
                            .header("Authorization", "Bearer staff-token")
                            .contentType("application/json").content("{\"reviewReason\":\"Reviewed\"}"))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(get(extensions).header("Authorization", "Bearer staff-token"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(context.getBean(com.rental.billing.service.PaymentExtensionService.class));
    }

    @Test
    void tenantAndOwnerCanReadExtensionHistoryThroughSecurityFilter() throws Exception {
        String extensions = "/api/invoices/" + ROOM_ID + "/payment-extensions";
        for (String role : List.of("TENANT", "OWNER")) {
            activeUser(role);
            mvc.perform(get(extensions).header("Authorization", "Bearer test-user"))
                    .andExpect(status().isOk());
            mvc.perform(get(extensions + "/details").header("Authorization", "Bearer test-user"))
                    .andExpect(status().isOk());
        }
        for (String role : List.of("STAFF", "CUSTOMER")) {
            activeUser(role);
            mvc.perform(get(extensions + "/details").header("Authorization", "Bearer test-user"))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void tenantCannotReadGlobalDebts() throws Exception {
        activeUser("TENANT");
        mvc.perform(get("/api/debts").header("Authorization", "Bearer tenant-token"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(context.getBean(com.rental.billing.service.InvoiceAccountService.class));
    }

    @Test
    void reservationRoutesRejectUserTokensAndCallerSuppliedServiceIdentity() throws Exception {
        String path = "/internal/payment-reservations/" + USER_ID;
        for (String role : List.of("TENANT", "OWNER", "STAFF")) {
            activeUser(role);
            mvc.perform(put(path).header("Authorization", "Bearer fixture-user-token")
                            .header("X-Service-Identity", "payment-service")).andExpect(status().isForbidden());
            mvc.perform(get(path).header("Authorization", "Bearer fixture-user-token"))
                    .andExpect(status().isForbidden());
            mvc.perform(post(path + "/release").header("Authorization", "Bearer fixture-user-token"))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(post(path + "/release").header("X-Service-Key", KEY)
                        .header("X-Service-Identity", "payment-service")).andExpect(status().isUnauthorized());
    }

    @Test
    void onlineLedgerApplyAndAckRemainLockedForUsersAndClaimedServiceHeaders() throws Exception {
        String path = "/internal/online-payment-applications";
        for (String role : List.of("TENANT", "OWNER", "STAFF")) {
            activeUser(role);
            mvc.perform(post(path).header("Authorization", "Bearer fixture-user-token")
                            .header("X-Service-Identity", "payment-service")).andExpect(status().isForbidden());
            mvc.perform(get(path + "/" + USER_ID).header("Authorization", "Bearer fixture-user-token"))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(post(path).header("X-Service-Key", KEY)
                        .header("X-Service-Identity", "payment-service")).andExpect(status().isUnauthorized());
    }

    @Test
    void onlyOwnerCanReachApprovalEndpointsAndInvalidAmountsAreRejected() throws Exception {
        String path = "/api/invoices/" + ROOM_ID + "/partial-payment-approvals";
        String approvalPath = path + "/" + USER_ID;
        for (String role : List.of("STAFF", "TENANT", "CUSTOMER")) {
            activeUser(role);
            mvc.perform(put(approvalPath).header("Authorization", "Bearer token")
                    .contentType("application/json").content("{\"amount\":10,\"reason\":\"Signed agreement\"}"))
                    .andExpect(status().isForbidden());
            mvc.perform(get(path).header("Authorization", "Bearer token")).andExpect(status().isForbidden());
        }
        activeUser("OWNER");
        for (String body : List.of("{\"amount\":10.5,\"reason\":\"Agreement\"}",
                "{\"amount\":0,\"reason\":\"Agreement\"}", "{\"amount\":10,\"reason\":\" \"}")) {
            mvc.perform(put(approvalPath).header("Authorization", "Bearer token")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(context.getBean(com.rental.billing.service.PartialPaymentApprovalService.class));
        mvc.perform(put(approvalPath).header("Authorization", "Bearer token")
                .contentType("application/json").content("{\"amount\":10,\"reason\":\"Agreement\"}"))
                .andExpect(status().isOk());
        mvc.perform(get(path).header("Authorization", "Bearer token")).andExpect(status().isOk());
    }

    @Test
    void invoiceCollectionsRequireStaffAndValidInput() throws Exception {
        String path = "/api/invoices/" + ROOM_ID + "/payment-collections";
        String body = """
                {"amount":100,"paymentMethod":"CASH","reference":"receipt","idempotencyKey":"%s"}
                """.formatted(java.util.UUID.randomUUID());
        mvc.perform(post(path).contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
        for (String role : List.of("OWNER", "TENANT", "CUSTOMER")) {
            activeUser(role);
            mvc.perform(post(path).header("Authorization", "Bearer collection-test")
                            .contentType("application/json").content(body))
                    .andExpect(status().isForbidden());
        }
        var collections = context.getBean(com.rental.billing.service.InvoicePaymentCollectionService.class);
        activeUser("STAFF");
        for (String invalid : List.of(body.replace("100", "0"), body.replace("CASH", "UNKNOWN"))) {
            mvc.perform(post(path).header("Authorization", "Bearer collection-test")
                            .contentType("application/json").content(invalid))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(collections);
        mvc.perform(post(path).header("Authorization", "Bearer collection-test")
                        .contentType("application/json").content(body))
                .andExpect(status().isOk());
        verify(collections).record(eq(java.util.UUID.fromString(ROOM_ID)), any(),
                argThat(auth -> USER_ID.equals(auth.getName())));
    }

    @Test
    void collectionHistoryAllowsStaffButVerificationRemainsOwnerOnly() throws Exception {
        String base = "/api/invoices/" + ROOM_ID + "/payment-collections";
        String verify = base + "/" + USER_ID + "/verify";
        for (String role : List.of("STAFF", "TENANT", "CUSTOMER")) {
            activeUser(role);
            var history = mvc.perform(get(base).header("Authorization", "Bearer verify-test"));
            if ("STAFF".equals(role)) history.andExpect(status().isOk());
            else history.andExpect(status().isForbidden());
            mvc.perform(post(verify).header("Authorization", "Bearer verify-test")
                            .contentType("application/json")
                            .content("{\"idempotencyKey\":\"" + java.util.UUID.randomUUID() + "\"}"))
                    .andExpect(status().isForbidden());
        }
        activeUser("OWNER");
        mvc.perform(get(base).header("Authorization", "Bearer verify-test"))
                .andExpect(status().isOk());
        mvc.perform(post(verify).header("Authorization", "Bearer verify-test")
                        .contentType("application/json")
                        .content("{\"idempotencyKey\":\"" + java.util.UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void ownerRoutesRequireCurrentActiveAuthRoleAndIgnoreIdentityHeaders() throws Exception {
        String base = "/api/invoices/" + ROOM_ID + "/payment-collections";
        String verify = base + "/" + USER_ID + "/verify";
        String body = "{\"idempotencyKey\":\"" + java.util.UUID.randomUUID() + "\"}";

        activeUser("STAFF"); // Auth's current role has changed or OWNER was revoked.
        mvc.perform(get(base).header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk());
        mvc.perform(post(verify).header("Authorization", "Bearer owner-token")
                        .contentType("application/json").content("{\"idempotencyKey\":\"" + java.util.UUID.randomUUID() + "\"}"))
                .andExpect(status().isForbidden());
        activeUser("OWNER");
        authBody = "{\"active\":false}"; // inactive account or revoked token.
        mvc.perform(get(base).header("Authorization", "Bearer owner-token"))
                .andExpect(status().isUnauthorized());

        authStatus = 503;
        mvc.perform(get(base).header("Authorization", "Bearer owner-token"))
                .andExpect(status().isServiceUnavailable());

        int beforeSpoof = authCalls;
        mvc.perform(get(base).header("X-User-Id", USER_ID).header("X-Role", "OWNER")
                        .header("X-Service-Key", KEY))
                .andExpect(status().isUnauthorized());
        assertEquals(beforeSpoof, authCalls);
    }

    @Test
    void staffCollectionHistoryRequiresCurrentAuthAndIgnoresIdentityHeaders() throws Exception {
        String base = "/api/invoices/" + ROOM_ID + "/payment-collections";
        mvc.perform(get(base).header("X-User-Id", USER_ID).header("X-Role", "STAFF"))
                .andExpect(status().isUnauthorized());
        activeUser("STAFF");
        authStatus = 503;
        mvc.perform(get(base).header("Authorization", "Bearer staff-history-token"))
                .andExpect(status().isServiceUnavailable());
        int beforeSpoof = authCalls;
        mvc.perform(get(base).header("X-User-Id", USER_ID).header("X-Role", "OWNER")
                        .header("X-Service-Key", KEY))
                .andExpect(status().isUnauthorized());
        assertEquals(beforeSpoof, authCalls);
    }

    @Test
    void cashHandoverRoutesEnforceStaffAndOwnerRoles() throws Exception {
        String base = "/api/invoices/" + ROOM_ID + "/payment-collections/" + USER_ID + "/cash-handover";
        String requestBody = "{\"reference\":\"bag-1\",\"idempotencyKey\":\"" + java.util.UUID.randomUUID() + "\"}";
        String confirmBody = "{\"idempotencyKey\":\"" + java.util.UUID.randomUUID() + "\"}";
        var handovers = context.getBean(com.rental.billing.service.InvoicePaymentCashHandoverService.class);

        for (String role : List.of("OWNER", "TENANT", "CUSTOMER")) {
            activeUser(role);
            mvc.perform(post(base).header("Authorization", "Bearer cash-handover-test")
                            .contentType("application/json").content(requestBody))
                    .andExpect(status().isForbidden());
        }
        activeUser("STAFF");
        mvc.perform(post(base).header("Authorization", "Bearer cash-handover-test")
                        .contentType("application/json").content(requestBody))
                .andExpect(status().isCreated());
        mvc.perform(get(base).header("Authorization", "Bearer cash-handover-test"))
                .andExpect(status().isOk());
        mvc.perform(post(base + "/confirm").header("Authorization", "Bearer cash-handover-test")
                        .contentType("application/json").content(confirmBody))
                .andExpect(status().isForbidden());
        verify(handovers).request(eq(java.util.UUID.fromString(ROOM_ID)),
                eq(java.util.UUID.fromString(USER_ID)), any(), argThat(auth -> USER_ID.equals(auth.getName())));

        activeUser("OWNER");
        mvc.perform(get(base).header("Authorization", "Bearer cash-handover-test"))
                .andExpect(status().isOk());
        mvc.perform(post(base + "/confirm").header("Authorization", "Bearer cash-handover-test")
                        .contentType("application/json").content(confirmBody))
                .andExpect(status().isOk());
        verify(handovers).confirm(eq(java.util.UUID.fromString(ROOM_ID)),
                eq(java.util.UUID.fromString(USER_ID)), any(), argThat(auth -> USER_ID.equals(auth.getName())));
    }


    private void activeUser(String role) {
        authBody = """
                {
                  "active": true,
                  "userId": "%s",
                  "username": "test-user",
                  "role": "%s",
                  "expiresAt": "%s"
                }
                """.formatted(
                        USER_ID, role, Instant.now().plusSeconds(3600));
    }

    private void postReading(int expectedStatus) throws Exception {
        mvc.perform(post("/api/meter-readings")
                        .header("Authorization", "Bearer test-user-token")
                        .contentType("application/json")
                        .content("""
                                {
                                  "propertyId": "%s",
                                  "roomId": "%s",
                                  "billingPeriod": "2026-01",
                                  "utilityType": "ELECTRICITY",
                                  "previousReading": 100,
                                  "currentReading": 150,
                                  "meterReplaced": false
                                }
                                """.formatted(USER_ID, ROOM_ID)))
                .andExpect(status().is(expectedStatus));
    }

    @TestConfiguration
    @EnableWebSecurity
    @EnableWebMvc
    @Import({SecurityConfig.class, IntegerMoneyConfiguration.class})
    static class TestConfig implements WebMvcConfigurer {
        private final JacksonJsonHttpMessageConverter jsonConverter;

        TestConfig(JsonMapperBuilderCustomizer integerMoneyCustomizer) {
            var builder = JsonMapper.builder();
            integerMoneyCustomizer.customize(builder);
            jsonConverter = new JacksonJsonHttpMessageConverter(builder);
        }

        @Override
        public void configureMessageConverters(HttpMessageConverters.ServerBuilder builder) {
            builder.withJsonConverter(jsonConverter);
        }

        @Bean com.rental.billing.service.PaymentExtensionService extensions() {
            return mock(com.rental.billing.service.PaymentExtensionService.class);
        }
        @Bean com.rental.billing.controller.PaymentExtensionController extensionController(
                com.rental.billing.service.PaymentExtensionService extensions) {
            return new com.rental.billing.controller.PaymentExtensionController(extensions);
        }
        @Bean com.rental.billing.service.ManualInvoicePaymentService manualPayments() {
            return mock(com.rental.billing.service.ManualInvoicePaymentService.class);
        }
        @Bean com.rental.billing.service.InvoicePaymentCollectionService collections() {
            return mock(com.rental.billing.service.InvoicePaymentCollectionService.class);
        }
        @Bean com.rental.billing.service.InvoicePaymentCollectionVerificationService collectionVerification() {
            return mock(com.rental.billing.service.InvoicePaymentCollectionVerificationService.class);
        }
        @Bean com.rental.billing.service.InvoicePaymentCashHandoverService cashHandovers() {
            return mock(com.rental.billing.service.InvoicePaymentCashHandoverService.class);
        }
        @Bean com.rental.billing.controller.InvoicePaymentCashHandoverController cashHandoverController(
                com.rental.billing.service.InvoicePaymentCashHandoverService cashHandovers) {
            return new com.rental.billing.controller.InvoicePaymentCashHandoverController(cashHandovers);
        }
        @Bean com.rental.billing.controller.InvoicePaymentCollectionController collectionController(
                com.rental.billing.service.InvoicePaymentCollectionService collections,
                com.rental.billing.service.InvoicePaymentCollectionVerificationService verification) {
            return new com.rental.billing.controller.InvoicePaymentCollectionController(collections, verification);
        }
        @Bean com.rental.billing.service.PartialPaymentApprovalService approvals() {
            return mock(com.rental.billing.service.PartialPaymentApprovalService.class);
        }
        @Bean com.rental.billing.controller.PartialPaymentApprovalController approvalController(
                com.rental.billing.service.PartialPaymentApprovalService approvals) {
            return new com.rental.billing.controller.PartialPaymentApprovalController(approvals);
        }
        @Bean com.rental.billing.service.InvoiceAccountService accounts() {
            return mock(com.rental.billing.service.InvoiceAccountService.class);
        }
        @Bean com.rental.billing.controller.InvoiceAccountController accountController(
                com.rental.billing.service.ManualInvoicePaymentService manual,
                com.rental.billing.service.InvoiceAccountService accounts) {
            return new com.rental.billing.controller.InvoiceAccountController(manual,accounts);
        }


        @Bean
        UtilityReadingRepository repository() {
            return mock(UtilityReadingRepository.class);
        }

        @Bean
        UtilityMeterLockRepository meterLocks() {
            return mock(UtilityMeterLockRepository.class);
        }

        @Bean
        com.rental.billing.service.MeterPropertyVerifier propertyVerifier() {
            return mock(com.rental.billing.service.MeterPropertyVerifier.class);
        }

        @Bean
        MeterReadingService service(
                UtilityReadingRepository repository,
                UtilityMeterLockRepository meterLocks,
                com.rental.billing.service.MeterPropertyVerifier propertyVerifier) {
            return new MeterReadingService(repository, meterLocks, propertyVerifier);
        }

        @Bean
        MeterReadingController controller(MeterReadingService service) {
            return new MeterReadingController(service);
        }
    }
}
