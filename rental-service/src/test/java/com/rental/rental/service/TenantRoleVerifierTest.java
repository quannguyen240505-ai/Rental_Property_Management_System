package com.rental.rental.service;

import com.rental.rental.service.TenantRoleVerifier.ReasonCode;
import com.rental.rental.service.TenantRoleVerifier.Verification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

import static com.rental.rental.service.TenantRoleVerifier.ReasonCode.*;
import static java.util.UUID.randomUUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TenantRoleVerifierTest {
    private final UUID target = randomUUID();
    private final UUID contract = randomUUID();
    private final UUID profile = randomUUID();
    private final UUID operation = randomUUID();
    private final UUID occupancy = randomUUID();
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ResultSet row = mock(ResultSet.class);
    private final TenantRoleVerifier verifier = new TenantRoleVerifier(jdbc);

    @BeforeEach
    void stubSnapshotQuery() throws SQLException {
        when(jdbc.query(anyString(), ArgumentMatchers.<ResultSetExtractor<Verification>>any(), any(byte[].class)))
                .thenAnswer(invocation -> invocation.<ResultSetExtractor<Verification>>getArgument(1).extractData(row));
        when(row.next()).thenReturn(true);
        when(row.getString("contract_status")).thenReturn("ACTIVE");
        when(row.getString("profile_user_id")).thenReturn(target.toString());
    }

    @Test
    void returnsCurrentVersionFromOneQueryAndConvertsSnapshotTimeToUtc() throws SQLException {
        when(row.getString("profile_id")).thenReturn(profile.toString());
        when(row.getString("activation_id")).thenReturn(operation.toString());
        when(row.getString("occupancy_id")).thenReturn(occupancy.toString());
        when(row.getString("activation_status")).thenReturn("ACKNOWLEDGED");
        when(row.getBoolean("ack_identity_matches")).thenReturn(true);
        when(row.getBoolean("has_ack_time")).thenReturn(true);
        when(row.getLong("version")).thenReturn(14L);
        when(row.getObject("verified_at", LocalDateTime.class))
                .thenReturn(LocalDateTime.parse("2026-12-24T12:05:06.123456"));

        assertEquals(new Verification(true, target, contract, profile, 14L, operation, occupancy,
                Instant.parse("2026-12-24T12:05:06.123456Z"), ELIGIBLE), verifier.verify(target, contract));
        verifySingleRead();
    }

    @Test
    void deniesUnknownContract() throws SQLException {
        when(row.next()).thenReturn(false);
        assertDenied(CONTRACT_NOT_FOUND);
    }

    @Test
    void deniesInactiveContractAndMismatchedTenant() throws SQLException {
        when(row.getString("profile_user_id")).thenReturn(randomUUID().toString());
        assertDenied(TENANT_IDENTITY_MISMATCH);
        when(row.getString("contract_status")).thenReturn("ENDED");
        assertDenied(CONTRACT_NOT_ACTIVE);
    }

    @ParameterizedTest
    @CsvSource({
            "PENDING,false,true,false,ACTIVATION_NOT_CONFIRMED",
            "ACKNOWLEDGED,false,true,false,ACTIVATION_NOT_CONFIRMED",
            "PENDING,true,true,false,OCCUPANCY_EVIDENCE_CONFLICT",
            "ACKNOWLEDGED,true,false,false,OCCUPANCY_EVIDENCE_CONFLICT",
            "ACKNOWLEDGED,true,true,true,OCCUPANCY_EVIDENCE_CONFLICT"
    })
    void deniesIncompleteOrConflictingLifecycleEvidence(String status, boolean hasAckTime,
            boolean identityMatches, boolean conflictingLifecycle, ReasonCode expected) throws SQLException {
        when(row.getString("activation_id")).thenReturn(operation.toString());
        when(row.getString("activation_status")).thenReturn(status);
        when(row.getBoolean("has_ack_time")).thenReturn(hasAckTime);
        when(row.getBoolean("ack_identity_matches")).thenReturn(identityMatches);
        when(row.getBoolean("conflicting_lifecycle")).thenReturn(conflictingLifecycle);
        assertDenied(expected);
        verifySingleRead();
    }

    private void assertDenied(ReasonCode reason) {
        assertEquals(Verification.denied(reason), verifier.verify(target, contract));
    }

    private void verifySingleRead() {
        verify(jdbc).query(startsWith("SELECT "), ArgumentMatchers.<ResultSetExtractor<Verification>>any(),
                aryEq(RentalFinanceOperationStore.bytes(contract)));
        verifyNoMoreInteractions(jdbc);
    }
}
