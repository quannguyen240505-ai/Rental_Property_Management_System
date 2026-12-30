package com.rental.billing;

import com.rental.billing.service.RentalSettlementClient;
import com.rental.billing.service.SettlementDraftService;
import com.rental.billing.service.SettlementDraftService.Deduction;
import com.rental.billing.service.SettlementDraftService.Request;
import com.rental.billing.service.SettlementDraftService.Snapshot;
import com.rental.billing.service.SettlementDraftStore;
import com.rental.billing.service.SettlementPreparationService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SettlementDraftServiceTest {
    private static final UUID CONTRACT = UUID.randomUUID();
    private static final UUID CHECKOUT = UUID.randomUUID();
    private static final UUID ROOM = UUID.randomUUID();
    private static final UUID PROPERTY = UUID.randomUUID();
    private static final UUID TENANT = UUID.randomUUID();
    private static final UUID OWNER = UUID.randomUUID();
    private final RentalSettlementClient rental = mock(RentalSettlementClient.class);
    private final SettlementPreparationService preparation = mock(SettlementPreparationService.class);
    private final SettlementDraftStore store = mock(SettlementDraftStore.class);
    private final SettlementDraftService service = new SettlementDraftService(rental, preparation, store);
    private final TestingAuthenticationToken owner = new TestingAuthenticationToken(OWNER.toString(), "", "ROLE_OWNER");

    @Test
    void draftUsesServerSnapshotsAndKeepsDeductionsPending() {
        when(rental.checkout(CONTRACT)).thenReturn(context(CHECKOUT, "ACTIVE"));
        when(rental.balance(CONTRACT)).thenReturn(new RentalSettlementClient.DepositBalance(CONTRACT, 4L, "VND",
                1_500_000L, 0L, 0L, 0L, 1_500_000L, List.of()));
        when(preparation.prepare(CONTRACT, owner)).thenReturn(new SettlementPreparationService.Preparation(CONTRACT,
                SettlementPreparationService.Readiness.NOT_READY, 700_000L, List.of()));
        service.save(new Request(CONTRACT, CHECKOUT, null,
                List.of(new Deduction(" Repair ", " ref-1 ", 100_000L))), owner);
        var capture = ArgumentCaptor.forClass(Snapshot.class);
        verify(store).save(capture.capture(), isNull());
        Snapshot snapshot = capture.getValue();
        assertEquals(CONTRACT, snapshot.contractId());
        assertEquals(TENANT, snapshot.tenantUserId());
        assertEquals(OWNER.toString(), snapshot.ownerUserId());
        assertEquals(4, snapshot.balanceVersion());
        assertEquals(700_000L, snapshot.recordedOutstandingAmount());
        assertEquals(1_500_000L, snapshot.rentalAvailableAmount());
        assertEquals(100_000L, snapshot.pendingDeductionAmount());
        assertEquals(List.of(new Deduction("Repair", "ref-1", 100_000L)), snapshot.deductions());
        verify(rental).checkout(CONTRACT);
        verify(rental).balance(CONTRACT);
        verifyNoMoreInteractions(rental);
    }

    @Test
    void tenantCannotCreateOrReadDraft() {
        var tenant = new TestingAuthenticationToken(TENANT.toString(), "", "ROLE_TENANT");
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.save(new Request(CONTRACT, CHECKOUT, null, List.of()), tenant)).getStatusCode().value());
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> service.get(CHECKOUT, tenant)).getStatusCode().value());
        verifyNoInteractions(rental, preparation, store);
    }

    @Test
    void duplicateEvidenceAndOverflowAreRejectedBeforeRemoteCalls() {
        var duplicate = new Request(CONTRACT, CHECKOUT, null,
                List.of(new Deduction("A", "receipt-1", 1L), new Deduction("B", " RECEIPT-1 ", 2L)));
        var overflow = new Request(CONTRACT, CHECKOUT, null,
                List.of(new Deduction("A", "ref-A", Long.MAX_VALUE), new Deduction("B", "ref-B", 1L)));
        for (var request : List.of(duplicate, overflow)) {
            assertEquals(400, assertThrows(ResponseStatusException.class,
                    () -> service.save(request, owner)).getStatusCode().value());
        }
        verifyNoInteractions(rental, preparation, store);
    }

    @Test
    void mismatchedOrEndedCheckoutNeverCreatesDraft() {
        var request = new Request(CONTRACT, CHECKOUT, null, List.of());
        when(rental.checkout(CONTRACT)).thenReturn(context(UUID.randomUUID(), "ACTIVE"), context(CHECKOUT, "ENDED"));
        for (int i = 0; i < 2; i++) {
            assertEquals(409, assertThrows(ResponseStatusException.class,
                    () -> service.save(request, owner)).getStatusCode().value());
        }
        verify(rental, never()).balance(any());
        verifyNoInteractions(preparation, store);
    }

    private static RentalSettlementClient.CheckoutContext context(UUID checkout, String status) {
        return new RentalSettlementClient.CheckoutContext(checkout, CONTRACT, ROOM, PROPERTY, TENANT,
                "2026-12-14", true, status, "2026-12-14T12:00:00");
    }
}
