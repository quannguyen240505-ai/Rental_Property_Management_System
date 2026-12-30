package com.rental.property.service;

import com.rental.property.dto.request.CreateViewingRequest;
import com.rental.property.notification.ViewingNotificationOutbox;
import com.rental.property.dto.response.ViewingResponse;
import com.rental.property.entity.*;
import com.rental.property.repository.RoomRepository;
import com.rental.property.repository.StaffPropertyAssignmentRepository;
import com.rental.property.repository.ViewingAppointmentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ViewingServiceTest {
    @Mock ViewingAppointmentRepository viewings;
    @Mock RoomRepository rooms;
    @Mock StaffPropertyAssignmentRepository assignments;
    @Mock ViewingActorLockService actorLocks;
    @Mock ViewingNotificationOutbox notices;

    private ViewingService service;
    private final UUID roomId = UUID.randomUUID();
    private final UUID propertyId = UUID.randomUUID();
    private final UUID customerId = UUID.randomUUID();
    private final UUID staffId = UUID.randomUUID();
    private final UUID viewingId = UUID.randomUUID();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-23T03:00:00Z"), ZoneId.of("Asia/Ho_Chi_Minh"));
    private final LocalDateTime start = LocalDateTime.of(2026, 11, 25, 10, 0);
    private final LocalDateTime end = start.plusMinutes(45);

    @BeforeEach
    void init() {
        service = new ViewingService(viewings, rooms, assignments, actorLocks, notices, clock);
    }

    private Room publishedRoom() {
        Property prop = new Property();
        ReflectionTestUtils.setField(prop, "id", propertyId);
        Room r = new Room();
        ReflectionTestUtils.setField(r, "id", roomId);
        r.setProperty(prop);
        r.setStatus(RoomStatus.AVAILABLE);
        r.setPublished(true);
        return r;
    }

    private ViewingAppointment requested(Room room) {
        ViewingAppointment v = new ViewingAppointment(room, customerId, start, end);
        ReflectionTestUtils.setField(v, "id", viewingId);
        return v;
    }

    private static void status(int code, Runnable call) {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, call::run);
        assertEquals(code, e.getStatusCode().value());
    }

    @Test
    void createRejectsPastTimes() {
        status(400, () -> service.create(new CreateViewingRequest(roomId,
                LocalDateTime.of(2026, 11, 22, 9, 0), end), customerId));
        verifyNoInteractions(viewings, rooms, notices);
    }

    @Test
    void createRejectsUnpublishedRoom() {
        Room r = publishedRoom(); r.setPublished(false);
        when(rooms.findForUpdateById(roomId)).thenReturn(Optional.of(r));
        status(409, () -> service.create(new CreateViewingRequest(roomId,start,end),customerId));
        verify(viewings, never()).saveAndFlush(any());
    }

    @Test
    void createRejectsDuplicateActiveRequest() {
        when(rooms.findForUpdateById(roomId)).thenReturn(Optional.of(publishedRoom()));
        when(viewings.countCustomerOverlap(eq(customerId),eq(roomId),anyList(),eq(start),eq(end)))
                .thenReturn(1L);
        status(409, () -> service.create(new CreateViewingRequest(roomId,start,end),customerId));
    }

    @Test
    void createKeepsRoomAvailableAndReturnsRequested() {
        Room r=publishedRoom();
        when(rooms.findForUpdateById(roomId)).thenReturn(Optional.of(r));
        when(viewings.saveAndFlush(any(ViewingAppointment.class))).thenAnswer(inv -> {
            ViewingAppointment v = inv.getArgument(0);
            ReflectionTestUtils.setField(v, "id", viewingId);
            return v;
        });
        ViewingResponse response=service.create(new CreateViewingRequest(roomId,start,end),customerId);
        assertEquals(ViewingStatus.REQUESTED,response.status());
        assertNull(response.staffId());
        assertEquals(RoomStatus.AVAILABLE,r.getStatus());
        verify(rooms, never()).saveAndFlush(any());
        verify(notices).requested(any(ViewingAppointment.class), eq(clock.instant()));
    }

    @Test
    void onlyOneClaimAllowedForSameViewing() {
        Room r=publishedRoom();
        ViewingAppointment v=requested(r);
        when(assignments.lockByStaffId(staffId)).thenReturn(List.of(new StaffPropertyAssignment(staffId,r.getProperty())));
        when(viewings.findRoomIdById(viewingId)).thenReturn(Optional.of(roomId));
        when(rooms.findForUpdateById(roomId)).thenReturn(Optional.of(r));
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        when(viewings.saveAndFlush(v)).thenReturn(v);
        assertEquals(ViewingStatus.CONFIRMED, service.claim(viewingId,staffId,true).status());
        status(409,()->service.claim(viewingId,staffId,true));
        verify(viewings, times(1)).saveAndFlush(v);
        verify(notices, times(1)).confirmed(v, clock.instant());
    }

    @Test
    void claimRejectsRoomTimeConflict() {
        Room r=publishedRoom(); ViewingAppointment v=requested(r);
        when(assignments.lockByStaffId(staffId)).thenReturn(List.of(new StaffPropertyAssignment(staffId,r.getProperty())));
        when(viewings.findRoomIdById(viewingId)).thenReturn(Optional.of(roomId));
        when(rooms.findForUpdateById(roomId)).thenReturn(Optional.of(r));
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        when(viewings.countRoomOverlap(roomId,viewingId,ViewingStatus.CONFIRMED,start,end)).thenReturn(1L);
        status(409,()->service.claim(viewingId,staffId,true));
        verify(viewings, never()).saveAndFlush(any());
    }

    @Test
    void claimRejectsStaffAlreadyBusyInAnotherRoom() {
        Room r=publishedRoom(); ViewingAppointment v=requested(r);
        when(assignments.lockByStaffId(staffId)).thenReturn(List.of(new StaffPropertyAssignment(staffId,r.getProperty())));
        when(viewings.findRoomIdById(viewingId)).thenReturn(Optional.of(roomId));
        when(rooms.findForUpdateById(roomId)).thenReturn(Optional.of(r));
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        when(viewings.countStaffOverlap(staffId,viewingId,ViewingStatus.CONFIRMED,start,end)).thenReturn(1L);
        status(409,()->service.claim(viewingId,staffId,true));
    }

    @Test
    void onlyAssignedStaffUpdatesResult() {
        Room r=publishedRoom(); ViewingAppointment v=requested(r);
        v.claim(staffId);
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        status(403,()->service.finish(viewingId,UUID.randomUUID(),false,ViewingStatus.COMPLETED,"Done"));
        verify(viewings, never()).saveAndFlush(any());
    }

    @Test
    void finishSavesNoShow() {
        service = new ViewingService(viewings, rooms, assignments, actorLocks, notices,
                Clock.fixed(end.plusSeconds(1).atZone(clock.getZone()).toInstant(),
                        clock.getZone()));
        Room r=publishedRoom(); ViewingAppointment v=requested(r); v.claim(staffId);
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        when(viewings.saveAndFlush(v)).thenReturn(v);
        assertEquals(ViewingStatus.NO_SHOW,
                service.finish(viewingId,staffId,false,ViewingStatus.NO_SHOW,"Customer absent").status());
    }

    @Test
    void customerCannotCancelAnotherUsersViewing() {
        ViewingAppointment v=requested(publishedRoom());
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        status(403,()->service.cancel(viewingId,UUID.randomUUID()));
        verifyNoInteractions(notices);
    }

    @Test
    void customerCanCancelRequestedViewing() {
        ViewingAppointment v=requested(publishedRoom());
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        when(viewings.saveAndFlush(v)).thenReturn(v);
        assertEquals(ViewingStatus.CANCELLED,service.cancel(viewingId,customerId).status());
        status(409, () -> service.cancel(viewingId,customerId));
        verify(notices, times(1)).cancelled(v, clock.instant());
    }

    @Test
    void assignedStaffCancelsRequestedAndNotifies() {
        Room r = publishedRoom(); ViewingAppointment v = requested(r);
        when(assignments.lockByStaffId(staffId)).thenReturn(List.of(new StaffPropertyAssignment(staffId,r.getProperty())));
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        when(viewings.saveAndFlush(v)).thenReturn(v);
        assertEquals(ViewingStatus.CANCELLED, service.cancelByManager(viewingId,staffId,false).status());
        assertEquals(staffId, v.getUpdatedBy());
        verify(notices).cancelledByManager(v,clock.instant());
        status(409, () -> service.cancelByManager(viewingId,staffId,false));
        verify(notices, times(1)).cancelledByManager(v,clock.instant());
    }

    @Test
    void staffOutsidePropertyCannotCancel() {
        ViewingAppointment v = requested(publishedRoom());
        Property other = new Property(); ReflectionTestUtils.setField(other,"id",UUID.randomUUID());
        when(assignments.lockByStaffId(staffId)).thenReturn(List.of(new StaffPropertyAssignment(staffId,other)));
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        status(403, () -> service.cancelByManager(viewingId,staffId,false));
        verify(viewings,never()).saveAndFlush(any()); verifyNoInteractions(notices);
    }

    @Test
    void staffCannotCancelOtherHandlersConfirmedViewing() {
        Room r = publishedRoom(); ViewingAppointment v = requested(r); v.claim(UUID.randomUUID());
        when(assignments.lockByStaffId(staffId)).thenReturn(List.of(new StaffPropertyAssignment(staffId,r.getProperty())));
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        status(403, () -> service.cancelByManager(viewingId,staffId,false));
        verifyNoInteractions(notices);
    }

    @Test
    void ownerCancelsOverdueRequestedButNotStartedConfirmed() {
        service = new ViewingService(viewings, rooms, assignments, actorLocks, notices,
                Clock.fixed(end.atZone(clock.getZone()).toInstant(),clock.getZone()));
        ViewingAppointment v = requested(publishedRoom());
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        when(viewings.saveAndFlush(v)).thenReturn(v);
        assertEquals(ViewingStatus.CANCELLED, service.cancelByManager(viewingId,staffId,true).status());
        ViewingAppointment confirmed = requested(publishedRoom()); confirmed.claim(staffId);
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(confirmed));
        status(409, () -> service.cancelByManager(viewingId,staffId,true));
        verify(viewings,never()).saveAndFlush(confirmed);
    }

    @Test
    void assignedHandlerCancelsFutureConfirmedViewing() {
        Room r = publishedRoom(); ViewingAppointment v = requested(r); v.claim(staffId);
        when(assignments.lockByStaffId(staffId)).thenReturn(List.of(new StaffPropertyAssignment(staffId,r.getProperty())));
        when(viewings.findForUpdate(viewingId)).thenReturn(Optional.of(v));
        when(viewings.saveAndFlush(v)).thenReturn(v);
        assertEquals(ViewingStatus.CANCELLED, service.cancelByManager(viewingId,staffId,false).status());
        verify(notices).cancelledByManager(v,clock.instant());
    }

    @Test
    void managedOwnerIncludesAllStatuses() {
        ViewingAppointment v = requested(publishedRoom());
        v.claim(staffId);
        v.finish(ViewingStatus.COMPLETED, "QA", staffId);
        when(viewings.findAllByOrderByStartAtAscIdAsc()).thenReturn(List.of(v));
        assertEquals(ViewingStatus.COMPLETED, service.managed(true, List.of()).getFirst().status());
        verify(viewings, never()).findByRoom_Property_IdInOrderByStartAtAscIdAsc(anyList());
    }

    @Test
    void managedStaffUsesAssignedPropertyScope() {
        ViewingAppointment v = requested(publishedRoom());
        v.claim(staffId);
        when(viewings.findByRoom_Property_IdInOrderByStartAtAscIdAsc(List.of(propertyId)))
                .thenReturn(List.of(v));
        ViewingResponse result = service.managed(false, List.of(propertyId)).getFirst();
        assertEquals(ViewingStatus.CONFIRMED, result.status());
        assertEquals(propertyId, result.propertyId());
        verify(viewings, never()).findAllByOrderByStartAtAscIdAsc();
    }

    @Test
    void managedWithNoAssignedPropertiesReturnsEmpty() {
        assertTrue(service.managed(false, List.of()).isEmpty());
        verifyNoInteractions(viewings);
    }

    @Test
    void availableForStaffUsesPropertyScope() {
        when(viewings.findByStatusAndRoom_Property_IdInOrderByStartAtAsc(
                ViewingStatus.REQUESTED, List.of(propertyId)))
                .thenReturn(List.of(requested(publishedRoom())));
        assertEquals(1, service.available(false,List.of(propertyId)).size());
        verify(viewings, never()).findByStatusOrderByStartAtAsc(any());
    }

    private void verifyFinishTime(
            LocalDateTime current,
            ViewingStatus result,
            boolean allowed) {

        service = new ViewingService(viewings, rooms, assignments, actorLocks, notices,
                Clock.fixed(current.atZone(clock.getZone()).toInstant(),
                        clock.getZone()));

        ViewingAppointment v = requested(publishedRoom());
        v.claim(staffId);

        when(viewings.findForUpdate(viewingId))
                .thenReturn(Optional.of(v));

        if (allowed) {
            when(viewings.saveAndFlush(v)).thenReturn(v);

            assertEquals(result,
                    service.finish(viewingId, staffId, false, result, "QA").status());

            verify(viewings).saveAndFlush(v);
            verify(notices).finished(v, current.atZone(clock.getZone()).toInstant());
        } else {
            status(409, () ->
                    service.finish(viewingId, staffId, false, result, "QA"));

            assertEquals(ViewingStatus.CONFIRMED, v.getStatus());
            verify(viewings, never()).saveAndFlush(any());
            verifyNoInteractions(notices);
        }
    }

    @Test
    void completedBeforeStartIsRejected() {
        verifyFinishTime(start.minusSeconds(1), ViewingStatus.COMPLETED, false);
    }

    @Test
    void completedAtStartIsAllowed() {
        verifyFinishTime(start, ViewingStatus.COMPLETED, true);
    }

    @Test
    void completedDuringViewingIsAllowed() {
        verifyFinishTime(start.plusMinutes(15), ViewingStatus.COMPLETED, true);
    }

    @Test
    void noShowBeforeEndIsRejected() {
        verifyFinishTime(end.minusSeconds(1), ViewingStatus.NO_SHOW, false);
    }

    @Test
    void noShowAtEndIsAllowed() {
        verifyFinishTime(end, ViewingStatus.NO_SHOW, true);
    }
}
