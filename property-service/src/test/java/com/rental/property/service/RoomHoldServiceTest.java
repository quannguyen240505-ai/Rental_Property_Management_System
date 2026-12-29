package com.rental.property.service;

import com.rental.property.dto.request.CreateRoomHoldRequest;
import com.rental.property.dto.response.ApprovalReadinessResponse.Reason;
import com.rental.property.entity.*;
import com.rental.property.repository.*;
import com.rental.property.integration.RoomHoldDepositClient;
import com.rental.property.integration.RoomHoldDepositClient.Receipt;
import com.rental.property.integration.RoomHoldDepositClient.Status;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RoomHoldServiceTest {
    private final RoomHoldRepository holds = mock(RoomHoldRepository.class);
    private final RoomRepository rooms = mock(RoomRepository.class);
    private final ViewingAppointmentRepository viewings = mock(ViewingAppointmentRepository.class);
    private final RoomHoldDepositClient deposits = mock(RoomHoldDepositClient.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-23T02:00:00Z"), ZoneId.of("Asia/Ho_Chi_Minh"));
    private final UUID roomId = UUID.randomUUID();
    private final UUID viewingId = UUID.randomUUID();
    private final UUID staffId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();
    private final Property property = mock(Property.class);
    private final Room room = mock(Room.class);
    private final ViewingAppointment viewing = mock(ViewingAppointment.class);
    private RoomHoldService service;

    @BeforeEach
    void setup() {
        reset(holds, rooms, viewings, property, room, viewing, deposits);
        service = new RoomHoldService(holds, rooms, viewings, deposits, clock);
        when(room.getId()).thenReturn(roomId);
        when(room.getProperty()).thenReturn(property);
        when(property.getId()).thenReturn(UUID.randomUUID());
        when(viewing.getId()).thenReturn(viewingId);
        when(viewing.getRoom()).thenReturn(room);
        when(viewing.getCustomerId()).thenReturn(customerId);
        when(viewing.getStaffId()).thenReturn(staffId);
        when(viewing.getStatus()).thenReturn(ViewingStatus.COMPLETED);
        when(viewings.findById(viewingId)).thenReturn(Optional.of(viewing));
        when(rooms.findForUpdateById(roomId)).thenReturn(Optional.of(room));
        when(room.getStatus()).thenReturn(RoomStatus.AVAILABLE);
        when(holds.saveAndFlush(any(RoomHold.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private LocalDateTime inHour() {
        return LocalDateTime.ofInstant(clock.instant(), clock.getZone()).plusHours(1);
    }

    @Test void viewingPropertyLookupUsesTheRoomInsideServiceBoundary() {
        UUID propertyId = UUID.randomUUID();
        when(property.getId()).thenReturn(propertyId);
        assertEquals(propertyId, service.viewingPropertyId(viewingId));
        verify(viewings).findById(viewingId);
        verify(viewing).getRoom();
    }

    @Test void nonexistentViewingPropertyLookupReturns404() {
        UUID unknownId=UUID.randomUUID();
        when(viewings.findById(unknownId)).thenReturn(Optional.empty());
        status(404,()->service.viewingPropertyId(unknownId));
    }

    private CreateRoomHoldRequest request() {
        return new CreateRoomHoldRequest(viewingId, "QA-RECEIPT-A", inHour());
    }

    private void status(int expected, Runnable action) {
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(expected, ex.getStatusCode().value());
    }

    @Test void staffCreatesPendingFromCompletedViewing() {
        var result = service.create(request(), staffId, true);
        assertEquals(RoomHoldStatus.PENDING_VERIFICATION, result.status());
        assertEquals(customerId, result.customerId());
        verify(room).setStatus(RoomStatus.RESERVED_PENDING);
        verify(rooms).saveAndFlush(room);
    }

    @Test void cannotCreateWithPastExpiry() {
        var request = new CreateRoomHoldRequest(viewingId,"RECEIPT",inHour().minusHours(2));
        status(400, () -> service.create(request,staffId,true));
        verifyNoInteractions(holds);
    }

    @Test void cannotCreateHoldForUncompletedViewing() {
        when(viewing.getStatus()).thenReturn(ViewingStatus.REQUESTED);
        status(409, () -> service.create(request(),staffId,true));
        verify(rooms,never()).saveAndFlush(any(Room.class));
    }

    @Test void cannotCreateForReservedRoom() {
        when(room.getStatus()).thenReturn(RoomStatus.RESERVED);
        status(409, () -> service.create(request(),staffId,true));
    }

    @Test void unrelatedStaffCannotCreateHold() {
        status(403, () -> service.create(request(),UUID.randomUUID(),true));
        verify(rooms,never()).findForUpdateById(any(UUID.class));
    }

    @Test void ownerCanCreateHold() {
        assertEquals(RoomHoldStatus.PENDING_VERIFICATION,
                service.create(request(),ownerId,false).status());
    }


@Test void createWithoutReceiptIsAllowedBeforePayment() {
    var noReceipt = new CreateRoomHoldRequest(viewingId, null, inHour());
    var result = service.create(noReceipt, staffId, true);
    assertEquals(RoomHoldStatus.PENDING_VERIFICATION, result.status());
    verify(holds, never()).existsByReceiptReference(any());
    verify(room).setStatus(RoomStatus.RESERVED_PENDING);
}

@Test void emptyLegacyReceiptStillRejected() {
    var blankReceipt = new CreateRoomHoldRequest(viewingId, "  ", inHour());
    status(400, () -> service.create(blankReceipt, staffId, true));
}

private RoomHold mockEligibilityHold(UUID holdId, RoomHoldStatus status, LocalDateTime expiry) {
    RoomHold hold = mock(RoomHold.class);
    when(holds.findById(holdId)).thenReturn(Optional.of(hold));
    when(hold.getId()).thenReturn(holdId);
    when(hold.getRoom()).thenReturn(room);
    when(hold.getStatus()).thenReturn(status);
    when(hold.getCustomerId()).thenReturn(customerId);
    when(hold.getExpiresAt()).thenReturn(expiry);
    return hold;
}

@Test void depositEligibilityTrueOnlyForPendingUnexpiredReservedRoom() {
    UUID holdId = UUID.randomUUID();
    mockEligibilityHold(holdId, RoomHoldStatus.PENDING_VERIFICATION, inHour());
    when(room.getStatus()).thenReturn(RoomStatus.RESERVED_PENDING);
    var response = service.depositEligibility(holdId);
    assertTrue(response.eligible());
    assertNull(response.reason());
    assertEquals(ZoneOffset.ofHours(7), response.expiresAt().getOffset());
    assertEquals(inHour(), response.expiresAt().toLocalDateTime());
    assertEquals(customerId, response.customerId());
    assertEquals(roomId, response.roomId());
}

@Test void depositEligibilityFalseForExpiredHold() {
    UUID holdId = UUID.randomUUID();
    mockEligibilityHold(holdId, RoomHoldStatus.PENDING_VERIFICATION, inHour().minusHours(2));
    when(room.getStatus()).thenReturn(RoomStatus.RESERVED_PENDING);
    var response = service.depositEligibility(holdId);
    assertFalse(response.eligible());
    assertEquals("HOLD_EXPIRED", response.reason());
}

@Test void depositEligibilityFalseForApprovedHold() {
    UUID holdId = UUID.randomUUID();
    mockEligibilityHold(holdId, RoomHoldStatus.APPROVED, inHour());
    when(room.getStatus()).thenReturn(RoomStatus.RESERVED);
    var response = service.depositEligibility(holdId);
    assertFalse(response.eligible());
    assertEquals("INVALID_HOLD_STATUS", response.reason());
}

    @Test void depositEligibilityFalseForWrongRoomStatus() {
        UUID holdId = UUID.randomUUID();
        mockEligibilityHold(holdId, RoomHoldStatus.PENDING_VERIFICATION, inHour());
        when(room.getStatus()).thenReturn(RoomStatus.AVAILABLE);
        var response = service.depositEligibility(holdId);
        assertFalse(response.eligible());
        assertEquals("INVALID_ROOM_STATUS", response.reason());
    }

    @Test void legacyReceiptReferenceMustNotBeInterpretedAsPaymentReceipt() {
        UUID holdId = UUID.randomUUID();
        RoomHold hold = mockEligibilityHold(holdId,
                RoomHoldStatus.PENDING_VERIFICATION, inHour());
        when(room.getStatus()).thenReturn(RoomStatus.RESERVED_PENDING);
        assertTrue(service.depositEligibility(holdId).eligible());
        verify(hold, never()).getReceiptReference();
    }

    @Test void depositEligibilityUnknownHoldReturns404() {
        UUID unknownId=UUID.randomUUID();
        when(holds.findById(unknownId)).thenReturn(Optional.empty());
        status(404,()->service.depositEligibility(unknownId));
    }

    @Test void duplicateReceiptIsRejected() {
        when(holds.existsByReceiptReference("QA-RECEIPT-A")).thenReturn(true);
        status(409, () -> service.create(request(),staffId,true));
    }

    private static final String PROOF = "DC-test-approved-receipt";

    private RoomHold approvalFixture(UUID id, RoomHoldStatus status, RoomStatus roomStatus) {
        RoomHold hold = mock(RoomHold.class);
        when(hold.getId()).thenReturn(id);
        when(hold.getRoom()).thenReturn(room);
        when(hold.getViewing()).thenReturn(viewing);
        when(hold.getStatus()).thenReturn(status);
        when(hold.getExpiresAt()).thenReturn(inHour());
        when(hold.getCustomerId()).thenReturn(customerId);
        when(holds.findRoomIdById(id)).thenReturn(Optional.of(roomId));
        when(holds.findForUpdate(id)).thenReturn(Optional.of(hold));
        when(holds.findById(id)).thenReturn(Optional.of(hold));
        when(room.getStatus()).thenReturn(roomStatus);
        return hold;
    }

    private Receipt eligible(UUID id) {
        return new Receipt(UUID.randomUUID(), PROOF, id, property.getId(), roomId, customerId,
                1L, Status.OWNER_VERIFIED, true, Reason.ELIGIBLE);
    }

    private void assertNoApproval(RoomHold hold) {
        verify(hold, never()).approve(any(), any(), any());
        verify(room, never()).setStatus(any());
        verify(holds, never()).saveAndFlush(any());
        verify(rooms, never()).saveAndFlush(any());
    }

    @Test void ownerApprovesWithMatchingPaymentEvidence() {
        UUID id = UUID.randomUUID();
        RoomHold hold = approvalFixture(id, RoomHoldStatus.PENDING_VERIFICATION, RoomStatus.RESERVED_PENDING);
        Receipt receipt = eligible(id);
        when(deposits.read(id)).thenReturn(Optional.of(receipt));
        service.approve(id, ownerId, " " + PROOF + " ");
        var calls = inOrder(deposits, hold, room, holds, rooms);
        calls.verify(deposits).read(id);
        calls.verify(hold).approve(eq(ownerId), eq(PROOF), any(LocalDateTime.class));
        calls.verify(holds).saveAndFlush(hold);
        calls.verify(room).setStatus(RoomStatus.RESERVED);
        calls.verify(rooms).saveAndFlush(room);
    }

    @Test void missingProofRejectedWithoutReadingPayment() {
        UUID id = UUID.randomUUID();
        RoomHold hold = approvalFixture(id, RoomHoldStatus.PENDING_VERIFICATION, RoomStatus.RESERVED_PENDING);
        status(400, () -> service.approve(id, ownerId, null));
        status(400, () -> service.approve(id, ownerId, " "));
        verifyNoInteractions(deposits);
        assertNoApproval(hold);
    }

    @ParameterizedTest
    @ValueSource(strings = {"reference", "hold", "property", "room", "customer"})
    void rejectsEachDepositIdentityMismatch(String field) {
        UUID id = UUID.randomUUID();
        RoomHold hold = approvalFixture(id, RoomHoldStatus.PENDING_VERIFICATION, RoomStatus.RESERVED_PENDING);
        Receipt match = eligible(id);
        UUID wrong = UUID.randomUUID();
        var evidence = new Receipt(match.receiptId(), field.equals("reference") ? "other" : PROOF,
                field.equals("hold") ? wrong : id, field.equals("property") ? wrong : match.propertyId(),
                field.equals("room") ? wrong : roomId, field.equals("customer") ? wrong : customerId,
                match.amount(), match.status(), true, Reason.ELIGIBLE);
        when(deposits.read(id)).thenReturn(Optional.of(evidence));
        status(409, () -> service.approve(id, ownerId, PROOF));
        assertNoApproval(hold);
    }

    @ParameterizedTest
    @ValueSource(strings = {"REPORTED", "CANCELLED", "TRANSFERRED", "OWNER_VERIFIED"})
    void rejectsIneligiblePaymentEvidence(String receiptStatus) {
        UUID id = UUID.randomUUID();
        RoomHold hold = approvalFixture(id, RoomHoldStatus.PENDING_VERIFICATION, RoomStatus.RESERVED_PENDING);
        Receipt match = eligible(id);
        when(deposits.read(id)).thenReturn(Optional.of(new Receipt(match.receiptId(), PROOF, id, match.propertyId(),
                roomId, customerId, match.amount(), Status.valueOf(receiptStatus), false, Reason.RECEIPT_NOT_USABLE)));
        status(409, () -> service.approve(id, ownerId, PROOF));
        assertNoApproval(hold);
    }

    @Test void cannotApproveExpiredHoldOrOneThatExpiresDuringVerification() {
        UUID id = UUID.randomUUID();
        RoomHold hold = approvalFixture(id, RoomHoldStatus.PENDING_VERIFICATION, RoomStatus.RESERVED_PENDING);
        when(hold.getExpiresAt()).thenReturn(inHour().minusHours(2));
        status(409, () -> service.approve(id, ownerId, PROOF));
        verifyNoInteractions(deposits);
        when(hold.getExpiresAt()).thenReturn(inHour(), inHour().minusHours(2));
        Receipt receipt = eligible(id);
        when(deposits.read(id)).thenReturn(Optional.of(receipt));
        status(409, () -> service.approve(id, ownerId, PROOF));
        verify(deposits).read(id);
        assertNoApproval(hold);
    }

    @Test void rejectsFinalizedHoldAndMismatchedRoomStatusBeforePayment() {
        UUID id = UUID.randomUUID();
        RoomHold hold = approvalFixture(id, RoomHoldStatus.APPROVED, RoomStatus.RESERVED);
        status(409, () -> service.approve(id, ownerId, PROOF));
        when(hold.getStatus()).thenReturn(RoomHoldStatus.PENDING_VERIFICATION);
        status(409, () -> service.approve(id, ownerId, PROOF));
        verifyNoInteractions(deposits);
        assertNoApproval(hold);
    }

    @Test void readinessUsesReadQueriesAndHidesReferenceOnMismatchAndMissingReceipt() {
        UUID id = UUID.randomUUID();
        RoomHold hold = approvalFixture(id, RoomHoldStatus.PENDING_VERIFICATION, RoomStatus.RESERVED_PENDING);
        Receipt receipt = eligible(id);
        when(deposits.read(id)).thenReturn(Optional.of(receipt));
        var ready = service.approvalReadiness(id);
        assertTrue(ready.eligible());
        assertEquals(Reason.ELIGIBLE, ready.reasonCode());
        assertEquals(PROOF, ready.verificationReference());
        assertEquals(ZoneOffset.ofHours(7), ready.expiresAt().getOffset());
        when(deposits.read(id)).thenReturn(Optional.of(new Receipt(receipt.receiptId(), PROOF, id,
                receipt.propertyId(), roomId, UUID.randomUUID(), 1L, Status.OWNER_VERIFIED, true, Reason.ELIGIBLE)));
        assertEquals(Reason.RECEIPT_HOLD_MISMATCH, service.approvalReadiness(id).reasonCode());
        when(deposits.read(id)).thenReturn(Optional.empty());
        var missing = service.approvalReadiness(id);
        assertFalse(missing.eligible());
        assertEquals(Reason.RECEIPT_NOT_FOUND, missing.reasonCode());
        assertNull(missing.verificationReference());
        verify(holds, never()).findForUpdate(any());
        verify(rooms, never()).findForUpdateById(any());
        assertNoApproval(hold);
    }

    @Test void readinessChecksLocalStateWithoutCallingPayment() {
        UUID id = UUID.randomUUID();
        RoomHold hold = approvalFixture(id, RoomHoldStatus.APPROVED, RoomStatus.RESERVED);
        assertEquals(Reason.HOLD_NOT_APPROVABLE, service.approvalReadiness(id).reasonCode());
        when(hold.getStatus()).thenReturn(RoomHoldStatus.PENDING_VERIFICATION);
        assertEquals(Reason.ROOM_NOT_RESERVED_PENDING, service.approvalReadiness(id).reasonCode());
        when(hold.getExpiresAt()).thenReturn(inHour().minusHours(2));
        assertEquals(Reason.HOLD_EXPIRED, service.approvalReadiness(id).reasonCode());
        verifyNoInteractions(deposits);
        assertNoApproval(hold);
    }

    @Test void cannotCancelWithoutDepositResolutionReference() {
        status(400, () -> service.cancel(UUID.randomUUID(),ownerId," "));
    }

    @Test void cannotExpireBeforeDeadline() {
        UUID id=UUID.randomUUID();
        RoomHold h=mock(RoomHold.class);
        when(h.getRoom()).thenReturn(room);
        when(h.getStatus()).thenReturn(RoomHoldStatus.PENDING_VERIFICATION);
        when(h.getExpiresAt()).thenReturn(inHour());
        when(holds.findRoomIdById(id)).thenReturn(Optional.of(roomId));
        when(holds.findForUpdate(id)).thenReturn(Optional.of(h));
        status(409, () -> service.expire(id,ownerId,"REFUND-SETTLED"));
    }
}
