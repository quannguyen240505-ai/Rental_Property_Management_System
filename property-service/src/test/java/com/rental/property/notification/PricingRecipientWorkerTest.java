package com.rental.property.notification;

import com.rental.property.integration.PropertyWorkloadHttp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.rental.property.notification.PricingRecipientWorker.Result.*;

class PricingRecipientWorkerTest {
    private final PricingRecipientSnapshot snapshots = mock(PricingRecipientSnapshot.class);
    private final PropertyRecipientLookup lookup = mock(PropertyRecipientLookup.class);
    private final PricingRecipientWorker worker = new PricingRecipientWorker(snapshots, lookup);
    private final PricingRecipientSnapshot.Claim claim = new PricingRecipientSnapshot.Claim(
            UUID.randomUUID(), UUID.randomUUID(), Instant.parse("2026-12-18T10:00:00Z"), UUID.randomUUID().toString(), 1);

    private void claimed() { when(snapshots.claim()).thenReturn(Optional.of(claim)); }

    @Test void noClaimDoesNotCallNetwork() {
        when(snapshots.claim()).thenReturn(Optional.empty());
        assertEquals(NO_WORK, worker.resolveOne());
        verifyNoInteractions(lookup);
        verify(snapshots).claim();
        verifyNoMoreInteractions(snapshots);
    }

    @Test void completesTenantSnapshotUsingPublicationInstantAndNoOwnerLookup() {
        claimed();
        var ids = List.of(UUID.randomUUID(), UUID.randomUUID());
        when(lookup.tenants(claim.propertyId(), claim.occurredAt())).thenReturn(ids);
        when(snapshots.complete(claim, ids)).thenReturn(true);
        assertEquals(RESOLVED, worker.resolveOne());
        var order = inOrder(snapshots, lookup);
        order.verify(snapshots).claim();
        order.verify(lookup).tenants(claim.propertyId(), claim.occurredAt());
        order.verify(snapshots).complete(claim, ids);
        verifyNoMoreInteractions(snapshots, lookup);
    }

    @Test void successfulEmptyTenantListIsResolved() {
        claimed();
        when(lookup.tenants(claim.propertyId(), claim.occurredAt())).thenReturn(List.of());
        when(snapshots.complete(claim, List.of())).thenReturn(true);
        assertEquals(RESOLVED, worker.resolveOne());
        verify(snapshots).complete(claim, List.of());
        verify(snapshots, never()).retry(any(), any());
    }

    @Test void lookupOutageRecordsFailureNotEmptySnapshot() {
        failure("LOOKUP_HTTP_503", PricingRecipientSnapshot.Failure.LOOKUP_ERROR, true, FAILURE_RECORDED);
    }

    @Test void malformedResponseRecordsInvalidResponse() {
        failure("INVALID_RESPONSE", PricingRecipientSnapshot.Failure.INVALID_RESPONSE, true, FAILURE_RECORDED);
    }

    @Test void staleRetryCannotOverwriteNewLease() {
        failure("LOOKUP_HTTP_403", PricingRecipientSnapshot.Failure.LOOKUP_ERROR, false, LEASE_LOST);
    }

    private void failure(String code, PricingRecipientSnapshot.Failure kind, boolean recorded,
                         PricingRecipientWorker.Result expected) {
        claimed();
        when(lookup.tenants(claim.propertyId(), claim.occurredAt())).thenThrow(new PropertyWorkloadHttp.Failure(code));
        when(snapshots.retry(claim, kind)).thenReturn(recorded);
        assertEquals(expected, worker.resolveOne());
        verify(snapshots).retry(claim, kind);
        verify(snapshots, never()).complete(any(), any());
    }

    @Test void staleCompletionDoesNotRetryOrPublish() {
        claimed();
        when(lookup.tenants(claim.propertyId(), claim.occurredAt())).thenReturn(List.of());
        when(snapshots.complete(claim, List.of())).thenReturn(false);
        assertEquals(LEASE_LOST, worker.resolveOne());
        verify(snapshots, never()).retry(any(), any());
    }

    @Test void nullOrNullElementCannotComplete() {
        claimed();
        when(lookup.tenants(claim.propertyId(), claim.occurredAt()))
                .thenReturn(null).thenReturn(Arrays.asList(UUID.randomUUID(), null));
        when(snapshots.retry(claim, PricingRecipientSnapshot.Failure.INVALID_RESPONSE)).thenReturn(true);
        assertEquals(FAILURE_RECORDED, worker.resolveOne());
        assertEquals(FAILURE_RECORDED, worker.resolveOne());
        verify(snapshots, times(2)).retry(claim, PricingRecipientSnapshot.Failure.INVALID_RESPONSE);
        verify(snapshots, never()).complete(any(), any());
    }

    @Test void persistenceFailurePropagatesForLeaseRecovery() {
        claimed();
        when(lookup.tenants(claim.propertyId(), claim.occurredAt())).thenReturn(List.of());
        when(snapshots.complete(claim, List.of())).thenThrow(new IllegalStateException("QA rollback"));
        assertThrows(IllegalStateException.class, worker::resolveOne);
        verify(snapshots, never()).retry(any(), any());
    }

    @Test void refusesAmbientTransactionBeforeClaim() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(IllegalStateException.class, worker::resolveOne);
            verifyNoInteractions(snapshots, lookup);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test void interruptedLookupLeavesLeaseForRecovery() {
        claimed();
        when(lookup.tenants(claim.propertyId(), claim.occurredAt())).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            throw new PropertyWorkloadHttp.Failure("INTERRUPTED");
        });
        try {
            assertThrows(PropertyWorkloadHttp.Failure.class, worker::resolveOne);
            assertTrue(Thread.currentThread().isInterrupted());
            verify(snapshots, never()).retry(any(), any());
            verify(snapshots, never()).complete(any(), any());
        } finally {
            Thread.interrupted();
        }
    }
}
