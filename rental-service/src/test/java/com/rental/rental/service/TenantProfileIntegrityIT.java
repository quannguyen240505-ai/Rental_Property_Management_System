package com.rental.rental.service;

import com.rental.rental.dto.CreateTenantProfileRequest;
import com.rental.rental.dto.TenantProfileResponse;
import com.rental.rental.property.PropertyVerificationClient;
import com.rental.rental.property.RoomContractEligibilityResponse;
import com.rental.rental.security.AuthIntrospectionClient;
import com.rental.rental.security.TenantAccountClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("integration")
@ContextConfiguration(initializers = RentalMySqlTestDataSource.class)
class TenantProfileIntegrityIT {
    private static final String OWNER = "Bearer owner-fixture";

    @Autowired TenantProfileService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @MockitoBean TenantAccountClient accounts;
    @MockitoBean AuthIntrospectionClient authentication;
    @MockitoBean PropertyVerificationClient property;

    @Test
    void uc06ReusesProfileAcrossDraftsAndPreservesAppliedDeposit() throws Exception {
        UUID user = UUID.randomUUID();
        UUID ownerId = UUID.randomUUID();
        UUID roomId = UUID.randomUUID();
        UUID otherRoomId = UUID.randomUUID();
        UUID propertyId = UUID.randomUUID();
        UUID holdId = UUID.randomUUID();
        when(authentication.introspect("owner-fixture")).thenReturn(
                new AuthIntrospectionClient.AuthUser(true, ownerId.toString(), "fixture", "OWNER", null));
        when(property.getContractEligibility(roomId, ownerId.toString())).thenReturn(
                new RoomContractEligibilityResponse(roomId, propertyId, "RESERVED", true, null,
                        true, holdId, "APPROVED", user));
        when(property.getContractEligibility(otherRoomId, ownerId.toString())).thenReturn(
                new RoomContractEligibilityResponse(otherRoomId, propertyId, "AVAILABLE", true, null,
                        false, null, null, null));
        try {
            String first = mvc.perform(post("/api/tenant-profiles").header(HttpHeaders.AUTHORIZATION, OWNER)
                            .contentType(MediaType.APPLICATION_JSON).content(profileBody(user, "First name")))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            String profileId = JsonMapper.builder().build().readTree(first).get("id").asText();

            String contractId = createDraft(roomId, profileId, holdId);
            jdbc.update("""
                    INSERT INTO contract_deposits (id, contract_id, source_receipt_id, applied_amount)
                    VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), 2500000)
                    """, UUID.randomUUID().toString(), contractId, UUID.randomUUID().toString());

            mvc.perform(post("/api/tenant-profiles").header(HttpHeaders.AUTHORIZATION, OWNER)
                            .contentType(MediaType.APPLICATION_JSON).content(profileBody(user, "Different name")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(profileId))
                    .andExpect(jsonPath("$.fullName").value("First name"));
            createDraft(otherRoomId, profileId, null);
            assertEquals(2, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM rental_contracts WHERE tenant_profile_id = UUID_TO_BIN(?)",
                    Integer.class, profileId));
            assertEquals("DRAFT", jdbc.queryForObject(
                    "SELECT status FROM rental_contracts WHERE id = UUID_TO_BIN(?)", String.class, contractId));
            assertEquals(2_500_000L, jdbc.queryForObject(
                    "SELECT SUM(applied_amount) FROM contract_deposits WHERE contract_id = UUID_TO_BIN(?)",
                    Long.class, contractId));
            verify(accounts, times(2)).requireEligible(user, OWNER);
        } finally {
            jdbc.update("""
                    DELETE d FROM contract_deposits d
                    JOIN rental_contracts c ON c.id = d.contract_id
                    WHERE c.room_id IN (UUID_TO_BIN(?), UUID_TO_BIN(?))
                    """, roomId.toString(), otherRoomId.toString());
            jdbc.update("DELETE FROM rental_contracts WHERE room_id IN (UUID_TO_BIN(?), UUID_TO_BIN(?))",
                    roomId.toString(), otherRoomId.toString());
            removeLinkedFixture(user);
        }
    }

    @Test
    void concurrentRequestsReturnOneCommittedProfileAndOneCreator() throws Exception {
        UUID user = UUID.randomUUID();
        int callers = 8;
        var ready = new CyclicBarrier(callers);
        doAnswer(invocation -> {
            ready.await(10, TimeUnit.SECONDS);
            return null;
        }).when(accounts).requireEligible(user, OWNER);

        try (var executor = Executors.newFixedThreadPool(callers)) {
            List<Future<TenantProfileService.CreationResult>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                String name = "Concurrent name " + i;
                futures.add(executor.submit(() -> service.create(request(user, name), OWNER)));
            }
            List<TenantProfileService.CreationResult> results = new ArrayList<>();
            for (var future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }
            var winners = results.stream().filter(TenantProfileService.CreationResult::created).toList();
            assertEquals(1, winners.size());
            var winner = winners.getFirst().profile();
            assertTrue(results.stream().allMatch(result -> winner.id().equals(result.profile().id())
                    && winner.fullName().equals(result.profile().fullName())));
            assertEquals(1, countLinked(user));
        } finally {
            removeLinkedFixture(user);
        }
    }

    @Test
    void accountVerificationFailurePreventsInsertAndReuse() {
        UUID user = UUID.randomUUID();
        try {
            doThrow(new ResponseStatusException(HttpStatus.NOT_FOUND)).when(accounts).requireEligible(user, OWNER);
            assertThrows(ResponseStatusException.class, () -> service.create(request(user, "Missing account"), OWNER));
            assertEquals(0, countLinked(user));

            doNothing().when(accounts).requireEligible(user, OWNER);
            var created = service.create(request(user, "Existing profile"), OWNER);
            doThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))
                    .when(accounts).requireEligible(user, OWNER);
            var failure = assertThrows(ResponseStatusException.class,
                    () -> service.create(request(user, "Attempted overwrite"), OWNER));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.getStatusCode());
            assertEquals("Existing profile", service.getById(created.profile().id()).fullName());
        } finally {
            removeLinkedFixture(user);
        }
    }

    @Test
    void ownerCanStillCreateDistinctLegacyProfilesWithoutAccount() {
        List<TenantProfileResponse> fixtures = new ArrayList<>();
        try {
            fixtures.add(service.create(request(null, "Legacy profile A"), OWNER).profile());
            fixtures.add(service.create(request(null, "Legacy profile B"), OWNER).profile());
            assertNotEquals(fixtures.get(0).id(), fixtures.get(1).id());
            for (var fixture : fixtures) {
                assertNull(service.getById(fixture.id()).userId());
            }
            verifyNoInteractions(accounts);
        } finally {
            for (var fixture : fixtures) {
                jdbc.update("DELETE FROM tenant_profiles WHERE id = UUID_TO_BIN(?)", fixture.id().toString());
            }
        }
    }

    private static CreateTenantProfileRequest request(UUID user, String name) {
        return new CreateTenantProfileRequest(user, name, null, null);
    }

    private int countLinked(UUID user) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tenant_profiles WHERE user_id = UUID_TO_BIN(?)",
                Integer.class, user.toString());
    }

    private void removeLinkedFixture(UUID user) {
        jdbc.update("DELETE FROM tenant_profiles WHERE user_id = UUID_TO_BIN(?)", user.toString());
    }

    private String createDraft(UUID roomId, String profileId, UUID holdId) throws Exception {
        String request = """
                {"roomId":"%s","tenantProfileId":"%s","holdId":%s,"startDate":"2027-01-01",
                 "endDate":"2027-02-01","rentAmount":1000000,"depositRequired":2500000}
                """.formatted(roomId, profileId, holdId == null ? "null" : "\"" + holdId + "\"");
        String response = mvc.perform(post("/api/contracts").header(HttpHeaders.AUTHORIZATION, OWNER)
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.tenantProfileId").value(profileId))
                .andReturn().getResponse().getContentAsString();
        return JsonMapper.builder().build().readTree(response).get("id").asText();
    }

    private static String profileBody(UUID user, String name) {
        return """
                {"userId":"%s","fullName":"%s"}
                """.formatted(user, name);
    }
}
