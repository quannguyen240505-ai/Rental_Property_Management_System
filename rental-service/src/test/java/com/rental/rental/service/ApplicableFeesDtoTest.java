package com.rental.rental.service;
import com.rental.rental.dto.ContractBillingContextResponse;
import com.rental.rental.dto.RentalContractResponse;
import com.rental.rental.entity.ApplicableFeesStatus;
import com.rental.rental.entity.RentalContract;
import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
class ApplicableFeesDtoTest {
    @Test
    void newEntityDefaultsToUnspecified() {
        RentalContract contract = new RentalContract();
        assertNull(contract.getApplicableFees());
        assertEquals(ApplicableFeesStatus.UNSPECIFIED,
                contract.getApplicableFeesStatus());
        assertEquals(0L, contract.getApplicableFeesVersion());
        assertNull(contract.getApplicableFeesFingerprint());
        assertNull(contract.getApplicableFeesConfirmedAt());
        assertNull(contract.getApplicableFeesConfirmedBy());
    }
    @Test
    void legacyContractConstructorRemainsCompatible() {
        RentalContractResponse response =
                new RentalContractResponse(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "DRAFT",
                        LocalDate.of(2026, 1, 1),
                        LocalDate.of(2027, 1, 1),
                        1000000L,
                        1000000L
                );
        assertNull(response.applicableFees());
        assertEquals("UNSPECIFIED",
                response.applicableFeesStatus());
        assertEquals(0L,
                response.applicableFeesVersion());
        assertNull(response.applicableFeesFingerprint());
    }
    @Test
    void confirmedEmptyIsDifferentFromUnspecified() {
        RentalContractResponse response =
                new RentalContractResponse(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "ACTIVE",
                        LocalDate.of(2026, 1, 1),
                        LocalDate.of(2027, 1, 1),
                        1000000L,
                        1000000L,
                        null,
                        List.of(),
                        "CONFIRMED",
                        1L,
                        ApplicableFeesCanonicalizer
                                .fingerprint(List.of())
                );
        assertNotNull(response.applicableFees());
        assertTrue(response.applicableFees().isEmpty());
        assertEquals("CONFIRMED",
                response.applicableFeesStatus());
        assertEquals(1L,
                response.applicableFeesVersion());
    }
    @Test
    void contractResponseDefensivelyCopiesFees() {
        List<String> fees =
                new ArrayList<>(List.of("WATER"));
        RentalContractResponse response =
                new RentalContractResponse(
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "ACTIVE",
                        LocalDate.of(2026, 1, 1),
                        LocalDate.of(2027, 1, 1),
                        1000000L,
                        1000000L,
                        null,
                        fees,
                        "CONFIRMED",
                        1L,
                        ApplicableFeesCanonicalizer
                                .fingerprint(fees)
                );
        fees.clear();
        assertEquals(List.of("WATER"),
                response.applicableFees());
        assertThrows(UnsupportedOperationException.class,
                () -> response.applicableFees().clear());
    }
    @Test
    void legacyBillingContextRemainsCompatible() {
        ContractBillingContextResponse response =
                legacyContext();
        assertNull(response.applicableFees());
        assertEquals("UNSPECIFIED",
                response.applicableFeesStatus());
        assertEquals(0L,
                response.applicableFeesVersion());
        assertNull(response.applicableFeesFingerprint());
        String hash =
                BillingContextFingerprint.compute(response);
        assertEquals(hash,
                BillingContextFingerprint.compute(
                        response.withFingerprint(hash)));
    }
    @Test
    void withFingerprintPreservesFeeFields() {
        ContractBillingContextResponse old =
                legacyContext();
        String feeHash =
                ApplicableFeesCanonicalizer.fingerprint(
                        List.of("WATER"));
        ContractBillingContextResponse response =
                new ContractBillingContextResponse(
                        old.contractId(),
                        old.propertyId(),
                        old.roomId(),
                        old.tenantUserId(),
                        old.contractStatus(),
                        old.startDate(),
                        old.endDate(),
                        old.periodNumber(),
                        old.periodStart(),
                        old.periodEndExclusive(),
                        old.billableUntilExclusive(),
                        old.rentAmount(),
                        old.termsVersion(),
                        old.occupants(),
                        null,
                        List.of("WATER"),
                        "CONFIRMED",
                        1L,
                        feeHash
                ).withFingerprint("sha256:test");
        assertEquals("sha256:test",
                response.contextFingerprint());
        assertEquals(List.of("WATER"),
                response.applicableFees());
        assertEquals("CONFIRMED",
                response.applicableFeesStatus());
        assertEquals(1L,
                response.applicableFeesVersion());
        assertEquals(feeHash,
                response.applicableFeesFingerprint());
    }
    private ContractBillingContextResponse legacyContext() {
        LocalDate start = LocalDate.of(2026, 1, 1);
        LocalDate end = start.plusMonths(1);
        UUID tenant = UUID.randomUUID();
        return new ContractBillingContextResponse(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                tenant,
                "ACTIVE",
                start,
                start.plusYears(1),
                1,
                start,
                end,
                end,
                1000000L,
                1,
                List.of(
                        new ContractBillingContextResponse
                                .OccupancyInterval(
                                tenant, start, end)),
                null
        );
    }
}
