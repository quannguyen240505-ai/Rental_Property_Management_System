package com.rental.rental.service;

import com.jayway.jsonpath.JsonPath;
import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.entity.ContractStatus;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.entity.TenantProfile;
import com.rental.rental.property.PropertyVerificationClient;
import com.rental.rental.property.RoomContractEligibilityResponse;
import com.rental.rental.repository.RentalContractRepository;
import com.rental.rental.repository.TenantProfileRepository;
import com.rental.rental.security.AuthIntrospectionClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.server.ResponseStatusException;

import java.nio.ByteBuffer;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("integration")
@TestPropertySource(properties = "rental.draft-management.enabled=true")
@ContextConfiguration(initializers = RentalMySqlTestDataSource.class)
class DraftContractManagementIT {

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TenantProfileRepository tenants;
    @Autowired private RentalContractRepository contracts;
    @MockitoBean private AuthIntrospectionClient auth;
    @MockitoBean private PropertyVerificationClient property;
    @MockitoBean private RentalContractAccessService contractAccess;
    @MockitoBean private PaymentReceiptClient paymentReceipts;

    private final UUID room = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();
    private final UUID otherOwner = UUID.randomUUID();
    private UUID tenant;

    @BeforeEach
    void setUp() {
        assertEquals("rental_test", jdbc.queryForObject("SELECT DATABASE()", String.class));

        TenantProfile profile = new TenantProfile();
        profile.setFullName("Phase 2 draft management fixture");
        tenant = tenants.save(profile).getId();

        when(auth.introspect("owner-token")).thenReturn(
                new AuthIntrospectionClient.AuthUser(true, owner.toString(), "owner", "OWNER", null));
        when(auth.introspect("other-owner-token")).thenReturn(
                new AuthIntrospectionClient.AuthUser(true, otherOwner.toString(), "other-owner", "OWNER", null));
        when(auth.introspect("staff-token")).thenReturn(
                new AuthIntrospectionClient.AuthUser(true, UUID.randomUUID().toString(), "staff", "STAFF", null));
        when(property.getContractEligibility(room, owner.toString())).thenReturn(
                new RoomContractEligibilityResponse(room, UUID.randomUUID(), "AVAILABLE", true, null,
                        false, null, null, null));
        doNothing().when(contractAccess).requireContractAccess(any(RentalContract.class));
        when(paymentReceipts.listTopupReceipts(any(UUID.class))).thenReturn(List.of());
    }

    @AfterEach
    void cleanUp() {
        byte[] roomBytes = toBytes(room);
        jdbc.update("DELETE FROM contract_deposits WHERE contract_id IN (SELECT id FROM rental_contracts WHERE room_id = ?)", roomBytes);
        jdbc.update("DELETE FROM rental_property_activation_intents WHERE contract_id IN (SELECT id FROM rental_contracts WHERE room_id = ?)", roomBytes);
        jdbc.update("DELETE FROM rental_contracts WHERE room_id = ?", roomBytes);
        jdbc.update("DELETE FROM room_activation_locks WHERE room_id = ?", roomBytes);
        jdbc.update("DELETE FROM tenant_profiles WHERE id = ?", toBytes(tenant));
    }

    @Test
    void editEligibleDraft_persistsReloadAndPreservesCreationRequestId() throws Exception {
        UUID reqId = UUID.randomUUID();
        var created = createDraft(reqId);
        UUID contractId = UUID.fromString(JsonPath.read(created, "$.id"));
        long initialVersion = ((Number) JsonPath.read(created, "$.version")).longValue();

        mvc.perform(patch("/api/contracts/{id}", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "expectedVersion": %d,
                                  "startDate": "2026-11-15",
                                  "endDate": "2027-05-15",
                                  "rentAmount": 3500000,
                                  "depositRequired": 4000000
                                }
                                """.formatted(initialVersion)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.startDate").value("2026-11-15"))
                .andExpect(jsonPath("$.endDate").value("2027-05-15"))
                .andExpect(jsonPath("$.rentAmount").value(3500000))
                .andExpect(jsonPath("$.depositRequired").value(4000000))
                .andExpect(jsonPath("$.creationRequestId").value(reqId.toString()))
                .andExpect(jsonPath("$.version").value(initialVersion + 1));

        mvc.perform(get("/api/contracts/{id}", contractId)
                        .header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startDate").value("2026-11-15"))
                .andExpect(jsonPath("$.rentAmount").value(3500000))
                .andExpect(jsonPath("$.creationRequestId").value(reqId.toString()))
                .andExpect(jsonPath("$.version").value(initialVersion + 1));

        // Stale edit rejected
        mvc.perform(patch("/api/contracts/{id}", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "expectedVersion": %d,
                                  "startDate": "2026-12-01",
                                  "endDate": "2027-06-01",
                                  "rentAmount": 4500000,
                                  "depositRequired": 4500000
                                }
                                """.formatted(initialVersion)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("CONTRACT_VERSION_CONFLICT"));
    }

    @Test
    void cancelEligibleDraft_retainsRowPreservesRequestIdAndAllowsNewDraft() throws Exception {
        UUID reqId = UUID.randomUUID();
        var created = createDraft(reqId);
        UUID contractId = UUID.fromString(JsonPath.read(created, "$.id"));
        long version = ((Number) JsonPath.read(created, "$.version")).longValue();

        mvc.perform(post("/api/contracts/{id}/cancel", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": " + version + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.creationRequestId").value(reqId.toString()))
                .andExpect(jsonPath("$.version").value(version + 1));

        // Row retained in DB
        assertEquals("CANCELLED", jdbc.queryForObject(
                "SELECT status FROM rental_contracts WHERE id = ?", String.class, toBytes(contractId)));

        // Duplicate cancel rejected
        mvc.perform(post("/api/contracts/{id}/cancel", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": " + version + "}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("CONTRACT_ALREADY_CANCELLED"));

        // Replaying cancelled creationRequestId returns cancelled row (never resurrects)
        mvc.perform(post("/api/contracts")
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody(reqId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(contractId.toString()))
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // A brand-new DRAFT with a new creationRequestId is allowed
        UUID newReqId = UUID.randomUUID();
        mvc.perform(post("/api/contracts")
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody(newReqId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.creationRequestId").value(newReqId.toString()));
    }

    @Test
    void failClosedForDepositHoldPendingActivationActiveEndedAndCrossOwner() throws Exception {
        // Applied deposit blocks cancel & edit
        UUID depositContract = UUID.fromString(JsonPath.read(createDraft(UUID.randomUUID(), 3_000_000L), "$.id"));
        jdbc.update("""
                INSERT INTO contract_deposits (id, contract_id, source_receipt_id, applied_amount)
                VALUES (?, ?, ?, 1500000)
                """, toBytes(UUID.randomUUID()), toBytes(depositContract), toBytes(UUID.randomUUID()));

        mvc.perform(post("/api/contracts/{id}/cancel", depositContract)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("DRAFT_HAS_APPLIED_DEPOSIT"));
        assertEquals(1500000L, jdbc.queryForObject(
                "SELECT SUM(applied_amount) FROM contract_deposits WHERE contract_id = ?",
                Long.class, toBytes(depositContract)));

        // Linked Hold blocks cancel & edit
        UUID holdContract = UUID.fromString(JsonPath.read(createDraft(UUID.randomUUID(), 3_100_000L), "$.id"));
        UUID holdId = UUID.randomUUID();
        jdbc.update("UPDATE rental_contracts SET hold_id = ? WHERE id = ?", toBytes(holdId), toBytes(holdContract));
        mvc.perform(post("/api/contracts/{id}/cancel", holdContract)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("DRAFT_HAS_LINKED_HOLD"));
        assertEquals(holdId, contracts.findById(holdContract).orElseThrow().getHoldId());

        // Pending activation intent blocks cancel
        UUID pendingContract = UUID.fromString(JsonPath.read(createDraft(UUID.randomUUID(), 3_200_000L), "$.id"));
        jdbc.update("""
                INSERT INTO rental_property_activation_intents
                    (operation_id, contract_id, property_id, room_id, occupancy_id, tenant_user_id, contract_version, status)
                VALUES (?, ?, ?, ?, ?, ?, 0, 'PENDING')
                """, toBytes(UUID.randomUUID()), toBytes(pendingContract), toBytes(UUID.randomUUID()),
                toBytes(room), toBytes(UUID.randomUUID()), toBytes(UUID.randomUUID()));
        mvc.perform(post("/api/contracts/{id}/cancel", pendingContract)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("DRAFT_HAS_PENDING_ACTIVATION"));

        // ACTIVE and ENDED rejected
        UUID activeContract = UUID.fromString(JsonPath.read(createDraft(UUID.randomUUID(), 3_300_000L), "$.id"));
        jdbc.update("UPDATE rental_contracts SET status = 'ACTIVE' WHERE id = ?", toBytes(activeContract));
        mvc.perform(patch("/api/contracts/{id}", activeContract)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "expectedVersion": 0,
                                  "startDate": "2026-12-01",
                                  "endDate": "2027-06-01",
                                  "rentAmount": 3500000,
                                  "depositRequired": 3500000
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("DRAFT_ONLY_EDIT_ALLOWED"));

        jdbc.update("UPDATE rental_contracts SET status = 'ENDED' WHERE id = ?", toBytes(activeContract));
        mvc.perform(post("/api/contracts/{id}/cancel", activeContract)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("DRAFT_ONLY_CANCEL_ALLOWED"));

        // Cross-owner rejected with 403
        UUID crossOwnerContract = UUID.fromString(JsonPath.read(createDraft(UUID.randomUUID(), 3_400_000L), "$.id"));
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "Not owner"))
                .when(contractAccess).requireContractAccess(argThat(c -> crossOwnerContract.equals(c.getId())));
        mvc.perform(post("/api/contracts/{id}/cancel", crossOwnerContract)
                        .header("Authorization", "Bearer other-owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isForbidden());
        assertEquals(ContractStatus.DRAFT, contracts.findById(crossOwnerContract).orElseThrow().getStatus());

        // Unapplied Payment topup receipt blocks cancel/edit even when Rental ledger is 0
        UUID paymentTopupContract = UUID.fromString(JsonPath.read(createDraft(UUID.randomUUID(), 3_500_000L), "$.id"));
        when(paymentReceipts.listTopupReceipts(paymentTopupContract)).thenReturn(List.of(
                new PaymentReceiptClient.ReceiptMetadata(UUID.randomUUID(), "TOPUP-UNAPPLIED", paymentTopupContract, null, room, UUID.randomUUID())));
        mvc.perform(post("/api/contracts/{id}/cancel", paymentTopupContract)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("DRAFT_HAS_PAYMENT_TOPUP_RECEIPT"));
        assertEquals(ContractStatus.DRAFT, contracts.findById(paymentTopupContract).orElseThrow().getStatus());
    }

    @Test
    void concurrentEditAndCancel_serializeCleanlyWithoutLostUpdates() throws Exception {
        UUID contractId = UUID.fromString(JsonPath.read(createDraft(UUID.randomUUID()), "$.id"));
        var statuses = raceTwo(
                () -> mvc.perform(patch("/api/contracts/{id}", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "expectedVersion": 0,
                                  "startDate": "2026-12-01",
                                  "endDate": "2027-06-01",
                                  "rentAmount": 3800000,
                                  "depositRequired": 3800000
                                }
                                """)).andReturn(),
                () -> mvc.perform(post("/api/contracts/{id}/cancel", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}")).andReturn()
        );

        assertTrue(statuses.contains(200), "Expected one winner: " + statuses);
        assertTrue(statuses.contains(409), "Expected one conflict: " + statuses);
        RentalContract finalState = contracts.findById(contractId).orElseThrow();
        assertEquals(1L, finalState.getVersion());
        assertTrue(finalState.getStatus() == ContractStatus.DRAFT || finalState.getStatus() == ContractStatus.CANCELLED);
    }

    @Test
    void concurrentDoubleCancel_succeedsExactlyOnce() throws Exception {
        UUID contractId = UUID.fromString(JsonPath.read(createDraft(UUID.randomUUID()), "$.id"));
        var statuses = raceTwo(
                () -> mvc.perform(post("/api/contracts/{id}/cancel", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}")).andReturn(),
                () -> mvc.perform(post("/api/contracts/{id}/cancel", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}")).andReturn()
        );

        assertEquals(List.of(200, 409), statuses.stream().sorted().toList());
        RentalContract finalState = contracts.findById(contractId).orElseThrow();
        assertEquals(ContractStatus.CANCELLED, finalState.getStatus());
        assertEquals(1L, finalState.getVersion());
    }

    private List<Integer> raceTwo(Callable<MvcResult> first, Callable<MvcResult> second) throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var f1 = pool.submit(() -> { ready.countDown(); start.await(5, TimeUnit.SECONDS); return first.call().getResponse().getStatus(); });
            var f2 = pool.submit(() -> { ready.countDown(); start.await(5, TimeUnit.SECONDS); return second.call().getResponse().getStatus(); });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            return List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
        }
    }

    private String createDraft(UUID reqId) throws Exception {
        return createDraft(reqId, 3_000_000L);
    }

    private String createDraft(UUID reqId, long rentAmount) throws Exception {
        return mvc.perform(post("/api/contracts")
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(draftBody(reqId, rentAmount)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    private String draftBody(UUID reqId) {
        return draftBody(reqId, 3_000_000L);
    }

    private String draftBody(UUID reqId, long rentAmount) {
        return """
                {
                  "roomId": "%s",
                  "tenantProfileId": "%s",
                  "startDate": "2026-11-01",
                  "endDate": "2027-05-01",
                  "rentAmount": %d,
                  "depositRequired": 3000000,
                  "creationRequestId": "%s"
                }
                """.formatted(room, tenant, rentAmount, reqId);
    }

    private static byte[] toBytes(UUID id) {
        return ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits())
                .array();
    }
}
