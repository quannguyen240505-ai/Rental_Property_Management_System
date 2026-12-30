package com.rental.rental.service;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.entity.ApplicableFeesStatus;
import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
class ApplicableFeesConfirmationTest {
    private final UUID owner = UUID.randomUUID();
    private final LocalDateTime now =
            LocalDateTime.of(2026, 12, 19, 12, 0);
    @Test
    void confirmsCanonicalFees() {
        RentalContract contract = new RentalContract();
        contract.confirmApplicableFees(
                List.of("WATER", "ELECTRICITY"), owner, now);
        assertEquals(ApplicableFeesStatus.CONFIRMED,
                contract.getApplicableFeesStatus());
        assertEquals(List.of("ELECTRICITY", "WATER"),
                contract.getApplicableFees());
        assertEquals(1L, contract.getApplicableFeesVersion());
        assertEquals(
                ApplicableFeesCanonicalizer.fingerprint(
                        List.of("ELECTRICITY", "WATER")),
                contract.getApplicableFeesFingerprint());
    }
    @Test
    void confirmsExplicitEmptySelection() {
        RentalContract contract = new RentalContract();
        contract.confirmApplicableFees(List.of(), owner, now);
        assertEquals(ApplicableFeesStatus.CONFIRMED,
                contract.getApplicableFeesStatus());
        assertNotNull(contract.getApplicableFees());
        assertTrue(contract.getApplicableFees().isEmpty());
        assertEquals(1L, contract.getApplicableFeesVersion());
    }
    @Test
    void replayPreservesVersionAndFingerprint() {
        RentalContract contract = new RentalContract();
        contract.confirmApplicableFees(
                List.of("WATER", "ELECTRICITY"), owner, now);
        String fingerprint =
                contract.getApplicableFeesFingerprint();
        contract.confirmApplicableFees(
                List.of("ELECTRICITY", "WATER"),
                owner, now.plusDays(1));
        assertEquals(1L, contract.getApplicableFeesVersion());
        assertEquals(fingerprint,
                contract.getApplicableFeesFingerprint());
    }
    @Test
    void rejectsChangedSelectionAfterConfirmation() {
        RentalContract contract = new RentalContract();
        contract.confirmApplicableFees(
                List.of("WATER"), owner, now);
        assertThrows(IllegalStateException.class,
                () -> contract.confirmApplicableFees(
                        List.of("ELECTRICITY"), owner, now));
        assertEquals(List.of("WATER"),
                contract.getApplicableFees());
        assertEquals(1L, contract.getApplicableFeesVersion());
    }
    @Test
    void rejectsDuplicateFees() {
        RentalContract contract = new RentalContract();
        assertThrows(IllegalArgumentException.class,
                () -> contract.confirmApplicableFees(
                        List.of("WATER", "WATER"), owner, now));
        assertEquals(ApplicableFeesStatus.UNSPECIFIED,
                contract.getApplicableFeesStatus());
        assertNull(contract.getApplicableFees());
    }
    @Test
    void rejectsNullSelection() {
        RentalContract contract = new RentalContract();
        assertThrows(IllegalArgumentException.class,
                () -> contract.confirmApplicableFees(
                        null, owner, now));
    }
    @Test
    void rejectsMissingConfirmationIdentity() {
        RentalContract contract = new RentalContract();
        assertThrows(IllegalArgumentException.class,
                () -> contract.confirmApplicableFees(
                        List.of("WATER"), null, now));
    }
    @Test
    void rejectsMissingConfirmationTime() {
        RentalContract contract = new RentalContract();
        assertThrows(IllegalArgumentException.class,
                () -> contract.confirmApplicableFees(
                        List.of("WATER"), owner, null));
    }
    @Test
    void protectsAgainstInputMutation() {
        RentalContract contract = new RentalContract();
        List<String> fees =
                new ArrayList<>(List.of("WATER"));
        contract.confirmApplicableFees(fees, owner, now);
        fees.add("ELECTRICITY");
        assertEquals(List.of("WATER"),
                contract.getApplicableFees());
    }
}
