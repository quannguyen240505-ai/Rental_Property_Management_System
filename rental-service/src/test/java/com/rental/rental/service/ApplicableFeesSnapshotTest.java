package com.rental.rental.service;
import com.rental.rental.entity.ApplicableFeesStatus;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.entity.RentalContract;
import org.junit.jupiter.api.Test;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
class ApplicableFeesSnapshotTest {
    private final RentalContract contract = new RentalContract();
    private BillingPeriodSnapshot snapshot() {
        BillingPeriodSnapshot snapshot =
                new BillingPeriodSnapshot();
        snapshot.setContract(contract);
        return snapshot;
    }
    private void confirm(List<String> fees) {
        contract.confirmApplicableFees(
                fees, UUID.randomUUID(),
                LocalDateTime.of(2026, 12, 19, 12, 0));
    }
    @Test
    void preservesUnspecifiedState() {
        BillingPeriodSnapshot snapshot = snapshot();
        snapshot.captureApplicableFees(contract);
        assertNull(snapshot.getApplicableFees());
        assertEquals(ApplicableFeesStatus.UNSPECIFIED,
                snapshot.getApplicableFeesStatus());
        assertEquals(0L, snapshot.getApplicableFeesVersion());
        assertNull(snapshot.getApplicableFeesFingerprint());
    }
    @Test
    void capturesConfirmedFees() {
        confirm(List.of("WATER", "ELECTRICITY"));
        BillingPeriodSnapshot snapshot = snapshot();
        snapshot.captureApplicableFees(contract);
        assertEquals(List.of("ELECTRICITY", "WATER"),
                snapshot.getApplicableFees());
        assertEquals(ApplicableFeesStatus.CONFIRMED,
                snapshot.getApplicableFeesStatus());
        assertEquals(contract.getApplicableFeesVersion(),
                snapshot.getApplicableFeesVersion());
        assertEquals(contract.getApplicableFeesFingerprint(),
                snapshot.getApplicableFeesFingerprint());
    }
    @Test
    void capturesExplicitEmptySelection() {
        confirm(List.of());
        BillingPeriodSnapshot snapshot = snapshot();
        snapshot.captureApplicableFees(contract);
        assertNotNull(snapshot.getApplicableFees());
        assertTrue(snapshot.getApplicableFees().isEmpty());
        assertEquals(ApplicableFeesStatus.CONFIRMED,
                snapshot.getApplicableFeesStatus());
    }
    @Test
    void historicalSnapshotDoesNotFollowContractConfirmation() {
        BillingPeriodSnapshot historical = snapshot();
        historical.captureApplicableFees(contract);
        confirm(List.of("WATER"));
        BillingPeriodSnapshot next = snapshot();
        next.captureApplicableFees(contract);
        assertNull(historical.getApplicableFees());
        assertEquals(ApplicableFeesStatus.UNSPECIFIED,
                historical.getApplicableFeesStatus());
        assertEquals(List.of("WATER"),
                next.getApplicableFees());
    }
    @Test
    void rejectsDifferentContract() {
        BillingPeriodSnapshot snapshot = snapshot();
        assertThrows(IllegalArgumentException.class,
                () -> snapshot.captureApplicableFees(
                        new RentalContract()));
    }
    @Test
    void rejectsRecaptureAfterConfirmation() {
        confirm(List.of("WATER"));
        BillingPeriodSnapshot snapshot = snapshot();
        snapshot.captureApplicableFees(contract);
        assertThrows(IllegalStateException.class,
                () -> snapshot.captureApplicableFees(contract));
    }
    @Test
    void rejectsMutationOfPersistedSnapshot() throws Exception {
        BillingPeriodSnapshot snapshot = snapshot();
        var id = BillingPeriodSnapshot.class
                .getDeclaredField("id");
        id.setAccessible(true);
        id.set(snapshot, UUID.randomUUID());
        confirm(List.of("WATER"));
        assertThrows(IllegalStateException.class,
                () -> snapshot.captureApplicableFees(contract));
        assertNull(snapshot.getApplicableFees());
    }
}
