package com.rental.rental.service;

import com.jayway.jsonpath.JsonPath;
import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.TenantProfile;
import com.rental.rental.property.PropertyVerificationClient;
import com.rental.rental.property.RoomContractEligibilityResponse;
import com.rental.rental.repository.TenantProfileRepository;
import com.rental.rental.security.AuthIntrospectionClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("integration")
@ContextConfiguration(initializers = RentalMySqlTestDataSource.class)
class DraftCreationConcurrencyIT {
    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TenantProfileRepository tenants;
    @MockitoBean private AuthIntrospectionClient auth;
    @MockitoBean private PropertyVerificationClient property;
    @MockitoBean private RentalContractAccessService contractAccess;

    private final UUID room = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private UUID tenant;

    @BeforeEach
    void setUp() {
        assertEquals("rental_test", jdbc.queryForObject("SELECT DATABASE()", String.class));

        TenantProfile profile = new TenantProfile();
        profile.setFullName("Draft creation QA fixture");
        tenant = tenants.save(profile).getId();

        var user = new AuthIntrospectionClient.AuthUser(
                true, owner.toString(), "draft-qa-owner", "OWNER", null);
        when(auth.introspect("client-one")).thenReturn(user);
        when(auth.introspect("client-two")).thenReturn(user);
        when(property.getContractEligibility(room, owner.toString())).thenReturn(
                new RoomContractEligibilityResponse(
                        room, UUID.randomUUID(), "AVAILABLE", true, null, false, null, null, null));
    }

    @AfterEach
    void cleanFixture() {
        if (tenant != null) {
            jdbc.update("DELETE FROM rental_contracts WHERE room_id = ? AND tenant_profile_id = ?",
                    bytes(room), bytes(tenant));
            jdbc.update("DELETE FROM room_activation_locks WHERE room_id = ?", bytes(room));
            tenants.deleteById(tenant);
        }
    }

    @Test
    void independentClientsWithIdenticalTermsCreateExactlyOneDraft() throws Exception {
        var one = UUID.randomUUID();
        var two = UUID.randomUUID();
        var results = concurrently(() -> create("client-one", one), () -> create("client-two", two));
        var codes = results.stream().map(result -> result.getResponse().getStatus()).sorted().toList();
        assertEquals(List.of(201, 409), codes);

        var rejected = results.stream().filter(result -> result.getResponse().getStatus() == 409)
                .findFirst().orElseThrow();
        assertEquals("DRAFT_REVIEW_REQUIRED", json(rejected, "$.message"));
        assertEquals(1, countDrafts());
    }

    @Test
    void concurrentReplaySharesOneIdAndDatesRoundTripThroughMySql() throws Exception {
        var key = UUID.randomUUID();
        var results = concurrently(() -> create("client-one", key), () -> create("client-two", key));
        assertEquals(List.of(201, 201),
                results.stream().map(result -> result.getResponse().getStatus()).toList());
        String contractId = json(results.getFirst(), "$.id");
        assertEquals(contractId, json(results.getLast(), "$.id"));
        assertEquals(1, countDrafts());
        assertEquals("2026-11-01/2027-05-01", jdbc.queryForObject("""
                SELECT CONCAT(start_date, '/', end_date)
                FROM rental_contracts WHERE id = ?
                """, String.class, bytes(UUID.fromString(contractId))));
        mvc.perform(get("/api/contracts/{id}", contractId).header("Authorization", "Bearer client-two"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startDate").value("2026-11-01"))
                .andExpect(jsonPath("$.endDate").value("2027-05-01"))
                .andExpect(jsonPath("$.creationRequestId").value(key.toString()));
    }

    @Test
    void differentDatesRentOrDepositAndFutureContractsRemainAllowed() throws Exception {
        assertEquals(201, create("client-one", UUID.randomUUID()).getResponse().getStatus());
        assertEquals(201, create("client-two", UUID.randomUUID(),
                "2027-05-01", "2027-11-23", 3500000, 7000000).getResponse().getStatus());
        assertEquals(201, create("client-two", UUID.randomUUID(),
                "2026-11-01", "2027-05-01", 3500001, 7000000).getResponse().getStatus());
        assertEquals(201, create("client-two", UUID.randomUUID(),
                "2026-11-01", "2027-05-01", 3500000, 7000001).getResponse().getStatus());
        assertEquals(4, countDrafts());
    }

    private List<MvcResult> concurrently(Callable<MvcResult> one, Callable<MvcResult> two) throws Exception {
        try (var executor = Executors.newFixedThreadPool(2)) {
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var first = executor.submit(() -> { ready.countDown(); start.await(); return one.call(); });
            var second = executor.submit(() -> { ready.countDown(); start.await(); return two.call(); });
            boolean bothReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            assertTrue(bothReady);
            return List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS));
        }
    }

    private MvcResult create(String token, UUID key) throws Exception {
        return create(token, key, "2026-11-01", "2027-05-01", 3500000, 7000000);
    }

    private MvcResult create(String token, UUID key, String start, String end, long rent, long deposit)
            throws Exception {
        return mvc.perform(post("/api/contracts")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "roomId": "%s",
                                  "tenantProfileId": "%s",
                                  "startDate": "%s",
                                  "endDate": "%s",
                                  "rentAmount": %d,
                                  "depositRequired": %d,
                                  "creationRequestId": "%s"
                                }
                                """.formatted(room, tenant, start, end, rent, deposit, key)))
                .andReturn();
    }

    private Integer countDrafts() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM rental_contracts
                WHERE room_id = ? AND tenant_profile_id = ? AND status = 'DRAFT'
                """, Integer.class, bytes(room), bytes(tenant));
    }

    private static String json(MvcResult result, String path) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(), path);
    }

    private static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }
}

