package com.rental.rental.service;

import com.rental.rental.access.RentalContractAccessService;
import com.rental.rental.dto.PropertyPricingResponse.Item;
import com.rental.rental.dto.PropertyPricingResponse.Policy;
import com.rental.rental.integration.RentalPropertyPricingClient;
import com.rental.rental.security.AuthIntrospectionClient;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "eureka.client.enabled=false")
@AutoConfigureMockMvc
@ActiveProfiles("integration")
@ContextConfiguration(initializers = RentalMySqlTestDataSource.class)
@Import(ApplicableFeesPricingSnapshotIT.UpgradeFixture.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApplicableFeesPricingSnapshotIT {
    private static final String READ = "/api/contracts/{id}";
    private static final String CONFIRM = READ + "/applicable-fees/confirm";
    private static final String PREVIEW = READ + "/applicable-fees/preview";
    private static final LocalDate START = LocalDate.of(2031, 1, 1);
    private static final String LEGACY_ID = UUID.randomUUID().toString();
    private static final String LEGACY_TENANT = UUID.randomUUID().toString();

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @MockitoBean private AuthIntrospectionClient auth;
    @MockitoBean private RentalContractAccessService access;
    @MockitoBean private RentalPropertyPricingClient pricing;
    @MockitoBean private BillingContextRoomClient rooms;

    private final UUID property = UUID.randomUUID();
    private final UUID room = UUID.randomUUID();
    private final UUID firstPolicy = UUID.randomUUID();
    private final UUID laterPolicy = UUID.randomUUID();
    private String contract;
    private String tenant;

    @BeforeEach
    void setup() {
        tenant = UUID.randomUUID().toString();
        contract = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO tenant_profiles (id, full_name) VALUES (UUID_TO_BIN(?), 'Pricing fixture')", tenant);
        jdbc.update("""
                INSERT INTO rental_contracts (id, room_id, tenant_profile_id, start_date, end_date, rent_amount, deposit_required)
                VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), ?, ?, 2000000, 1000000)
                """, contract, room.toString(), tenant, START, START.plusYears(1));
        String owner = UUID.randomUUID().toString();
        for (String token : List.of("pricing-owner", "pricing-owner-new-session")) {
            when(auth.introspect(token)).thenReturn(
                    new AuthIntrospectionClient.AuthUser(true, owner, "owner", "OWNER", null));
        }
        when(rooms.verifiedPropertyId(room)).thenReturn(property);
    }

    @AfterEach
    void cleanContract() {
        jdbc.update("DELETE FROM rental_contracts WHERE id = UUID_TO_BIN(?)", contract);
        jdbc.update("DELETE FROM tenant_profiles WHERE id = UUID_TO_BIN(?)", tenant);
    }

    @AfterAll
    void cleanLegacyFixture() {
        jdbc.update("DELETE FROM contract_deposits WHERE contract_id = UUID_TO_BIN(?)", LEGACY_ID);
        jdbc.update("DELETE FROM rental_contracts WHERE id = UUID_TO_BIN(?)", LEGACY_ID);
        jdbc.update("DELETE FROM tenant_profiles WHERE id = UUID_TO_BIN(?)", LEGACY_TENANT);
    }

    @Test
    void preservesConfirmedLegacyCodesAndDepositWithoutInventingPrices() throws Exception {
        mvc.perform(get(READ, LEGACY_ID).header("Authorization", "Bearer pricing-owner"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applicableFeesStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.applicableFees[0]").value("WATER"))
                .andExpect(jsonPath("$.applicableFeesVersion").value(1))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot").doesNotExist())
                .andExpect(jsonPath("$.rentAmount").value(2000000))
                .andExpect(jsonPath("$.depositRequired").value(1000000));
        assertEquals(600000L, jdbc.queryForObject("""
                SELECT applied_amount FROM contract_deposits WHERE contract_id = UUID_TO_BIN(?)
                """, Long.class, LEGACY_ID));

        mvc.perform(post(CONFIRM, LEGACY_ID).header("Authorization", "Bearer pricing-owner")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(confirmation(firstPolicy, 2, 1, List.of("WATER"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("CONFIRMED_PRICING_SNAPSHOT_UNAVAILABLE"));
        assertNull(jdbc.queryForObject("""
                SELECT applicable_fees_pricing_snapshot FROM rental_contracts WHERE id = UUID_TO_BIN(?)
                """, String.class, LEGACY_ID));
        verifyNoInteractions(pricing, rooms);
    }

    @Test
    void persistsSelectedPricesAndServesThemAfterPropertyChanges() throws Exception {
        var fees = List.of("ELECTRICITY", "WATER");
        var original = new Policy(firstPolicy, 2, START.minusDays(1), null, List.of(
                new Item("ELECTRICITY", "ELECTRICITY", "Điện", "KWH", 3500L),
                new Item("WATER", "WATER", "Nước", "M3", Long.MAX_VALUE)
        ), null);
        when(pricing.read(property, START, fees)).thenReturn(original);
        mvc.perform(post(CONFIRM, contract).header("Authorization", "Bearer pricing-owner")
                        .contentType(MediaType.APPLICATION_JSON).content(confirmation(firstPolicy, 2, 0, fees)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applicableFeesVersion").value(1))
                .andExpect(jsonPath("$.applicableFeesFingerprint").value(ApplicableFeesCanonicalizer.fingerprint(fees)))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.items[0].unitPrice").value("3500"));

        var changed = new Policy(laterPolicy, 3, START, null, List.of(
                new Item("ELECTRICITY", "ELECTRICITY", "Điện", "KWH", 5600L),
                new Item("WATER", "WATER", "Nước", "M3", 25000L)
        ), null);
        doReturn(changed).when(pricing).read(property, START, fees);
        clearInvocations(pricing, rooms);
        mvc.perform(get(READ, contract).header("Authorization", "Bearer pricing-owner-new-session"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applicableFeesStatus").value("CONFIRMED"))
                .andExpect(jsonPath("$.applicableFeesVersion").value(1))
                .andExpect(jsonPath("$.applicableFeesFingerprint").value(ApplicableFeesCanonicalizer.fingerprint(fees)))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.policyId").value(firstPolicy.toString()))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.version").value(2))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.currency").value("VND"))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.items[0].chargeCode").value("ELECTRICITY"))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.items[0].unit").value("KWH"))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.items[0].unitPrice").value("3500"))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.items[1].unitPrice").value(Long.toString(Long.MAX_VALUE)));
        mvc.perform(post(PREVIEW, contract).header("Authorization", "Bearer pricing-owner-new-session")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"applicableFees":["ELECTRICITY","WATER"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.policy.policyId").value(firstPolicy.toString()));
        mvc.perform(post(CONFIRM, contract).header("Authorization", "Bearer pricing-owner-new-session")
                        .contentType(MediaType.APPLICATION_JSON).content(confirmation(laterPolicy, 3, 1, fees)))
                .andExpect(status().isConflict());
        mvc.perform(post(CONFIRM, contract).header("Authorization", "Bearer pricing-owner-new-session")
                        .contentType(MediaType.APPLICATION_JSON).content(confirmation(firstPolicy, 2, 1, fees)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applicableFeesVersion").value(1))
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.items[0].unitPrice").value("3500"));
        verifyNoInteractions(pricing, rooms);
    }

    @Test
    void persistsAnExplicitEmptyFeeSelectionWithPolicyIdentity() throws Exception {
        when(pricing.read(property, START, List.of())).thenReturn(
                new Policy(firstPolicy, 2, START, null, List.of(), null));
        mvc.perform(post(CONFIRM, contract).header("Authorization", "Bearer pricing-owner")
                        .contentType(MediaType.APPLICATION_JSON).content(confirmation(firstPolicy, 2, 0, List.of())))
                .andExpect(status().isOk());
        mvc.perform(get(READ, contract).header("Authorization", "Bearer pricing-owner"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.applicableFees").isEmpty())
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.items").isEmpty())
                .andExpect(jsonPath("$.applicableFeesPricingSnapshot.policy.policyId").value(firstPolicy.toString()));
    }

    private static String confirmation(UUID policyId, int policyVersion, int feeVersion, List<String> codes) {
        String fees = codes.isEmpty() ? "" : "\"" + String.join("\",\"", codes) + "\"";
        return """
                {"applicableFees":[%s],"expectedFeesVersion":%d,"expectedFeesFingerprint":"%s",
                 "policyId":"%s","policyVersion":%d}
                """.formatted(fees, feeVersion, ApplicableFeesCanonicalizer.fingerprint(codes), policyId, policyVersion);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class UpgradeFixture {
        @Bean
        FlywayMigrationStrategy preserveLegacyContract() {
            return flyway -> {
                var current = flyway.info().current();
                if (current == null || current.getVersion().compareTo(MigrationVersion.fromVersion("18")) < 0) {
                    Flyway.configure().configuration(flyway.getConfiguration()).target("17").load().migrate();
                }
                // In a fresh schema this fixture is written before V18. Also works if other ITs migrated first.
                var db = new JdbcTemplate(flyway.getConfiguration().getDataSource());
                db.update("INSERT INTO tenant_profiles (id, full_name) VALUES (UUID_TO_BIN(?), 'Legacy fee fixture')",
                        LEGACY_TENANT);
                db.update("""
                        INSERT INTO rental_contracts (id, room_id, tenant_profile_id, status, start_date, end_date,
                            rent_amount, deposit_required, applicable_fees, applicable_fees_status,
                            applicable_fees_version, applicable_fees_fingerprint, applicable_fees_confirmed_at,
                            applicable_fees_confirmed_by)
                        VALUES (UUID_TO_BIN(?), UUID_TO_BIN(UUID()), UUID_TO_BIN(?), 'ACTIVE', ?, ?,
                            2000000, 1000000, JSON_ARRAY('WATER'), 'CONFIRMED', 1, ?, UTC_TIMESTAMP(), UUID_TO_BIN(UUID()))
                        """, LEGACY_ID, LEGACY_TENANT, START, START.plusYears(1),
                        ApplicableFeesCanonicalizer.fingerprint(List.of("WATER")));
                db.update("""
                        INSERT INTO contract_deposits (id, contract_id, applied_amount)
                        VALUES (UUID_TO_BIN(UUID()), UUID_TO_BIN(?), 600000)
                        """, LEGACY_ID);
                flyway.migrate();
            };
        }
    }
}
