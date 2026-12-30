package com.rental.property.service;

import com.rental.property.dto.request.CreateViewingRequest;
import com.rental.property.notification.ViewingNotificationOutbox;
import com.rental.property.dto.response.ViewingResponse;
import com.rental.property.entity.Room;
import com.rental.property.entity.RoomStatus;
import com.rental.property.entity.ViewingAppointment;
import com.rental.property.entity.ViewingStatus;
import com.rental.property.repository.RoomRepository;
import com.rental.property.repository.StaffPropertyAssignmentRepository;
import com.rental.property.repository.ViewingAppointmentRepository;
import org.springframework.http.HttpStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

@Service
public class ViewingService {
    private static final List<ViewingStatus> OPEN =
            List.of(ViewingStatus.REQUESTED, ViewingStatus.CONFIRMED);
    private final ViewingAppointmentRepository viewings;
    private final RoomRepository rooms;
    private final StaffPropertyAssignmentRepository assignments;
    private final ViewingActorLockService actorLocks;
    private final Clock clock;
    private final ViewingNotificationOutbox notices;

    @Autowired
    public ViewingService(ViewingAppointmentRepository viewings, RoomRepository rooms,
                          StaffPropertyAssignmentRepository assignments,
                          ViewingActorLockService actorLocks, ViewingNotificationOutbox notices) {
        this(viewings, rooms, assignments, actorLocks, notices,
                Clock.system(ZoneId.of("Asia/Ho_Chi_Minh")));
    }

    // Package-private constructor for deterministic unit tests.
    ViewingService(ViewingAppointmentRepository viewings, RoomRepository rooms,
                   StaffPropertyAssignmentRepository assignments,
                   ViewingActorLockService actorLocks, ViewingNotificationOutbox notices, Clock clock) {
        this.viewings = viewings;
        this.rooms = rooms;
        this.assignments = assignments;
        this.actorLocks = actorLocks;
        this.clock = clock;
        this.notices = notices;
    }

    private LocalDateTime now() { return LocalDateTime.now(clock); }

    private ViewingAppointment getEntity(UUID id) {
        return viewings.findById(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Viewing not found"));
    }

    private ViewingResponse map(ViewingAppointment v) {
        return new ViewingResponse(v.getId(), v.getRoom().getId(),
                v.getRoom().getProperty().getId(), v.getCustomerId(), v.getStaffId(),
                v.getStatus(), v.getStartAt(), v.getEndAt(), v.getResultNotes(),
                v.getCreatedAt(), v.getUpdatedAt());
    }

    // READ_COMMITTED makes the overlap query see commits made while waiting on room lock.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ViewingResponse create(CreateViewingRequest req, UUID customerId) {
        if (req == null || req.roomId() == null || req.startAt() == null || req.endAt() == null
                || !req.endAt().isAfter(req.startAt()) || !req.startAt().isAfter(now())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid future viewing time");
        }
        // Acquire room mutex BEFORE the first overlap read, across all app instances.
        Room r = rooms.findForUpdateById(req.roomId()).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Room not found"));
        if (!Boolean.TRUE.equals(r.getPublished()) || r.getStatus() != RoomStatus.AVAILABLE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Room not available for viewing");
        }
        if (viewings.countCustomerOverlap(customerId, r.getId(), OPEN,
                req.startAt(), req.endAt()) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Duplicate active viewing request");
        }
        ViewingAppointment saved = viewings.saveAndFlush(
                new ViewingAppointment(r, customerId, req.startAt(), req.endAt()));
        notices.requested(saved, clock.instant());
        // A viewing NEVER transitions the room to RESERVED_PENDING/RESERVED.
        return map(saved);
    }

    @Transactional(readOnly = true)
    public ViewingResponse get(UUID id) { return map(getEntity(id)); }

    @Transactional(readOnly = true)
    public List<ViewingResponse> mine(UUID customerId) {
        return viewings.findByCustomerIdOrderByCreatedAtDesc(customerId)
                .stream().map(this::map).toList();
    }

    @Transactional(readOnly = true)
    public List<ViewingResponse> available(boolean owner, List<UUID> assignedPropertyIds) {
        List<ViewingAppointment> result = owner
                ? viewings.findByStatusOrderByStartAtAsc(ViewingStatus.REQUESTED)
                : assignedPropertyIds.isEmpty() ? List.of()
                : viewings.findByStatusAndRoom_Property_IdInOrderByStartAtAsc(
                        ViewingStatus.REQUESTED, assignedPropertyIds);
        return result.stream().map(this::map).toList();
    }

    /** Management history: OWNER sees all; STAFF sees assigned properties only. */
    @Transactional(readOnly = true)
    public List<ViewingResponse> managed(boolean owner, List<UUID> assignedPropertyIds) {
        List<ViewingAppointment> result = owner
                ? viewings.findAllByOrderByStartAtAscIdAsc()
                : assignedPropertyIds.isEmpty() ? List.of()
                : viewings.findByRoom_Property_IdInOrderByStartAtAscIdAsc(assignedPropertyIds);
        return result.stream().map(this::map).toList();
    }

    /** Lock order: actor mutex -> STAFF assignments (if STAFF) -> room -> viewing.
     * The actor mutex also covers OWNER (who has no assignment row to lock).
     * READ_COMMITTED avoids stale snapshot overlap counts after lock contention.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ViewingResponse claim(UUID id, UUID actorId, boolean staffActor) {
        actorLocks.lock(actorId);
        if (staffActor && assignments.lockByStaffId(actorId).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "No assigned property");
        }
        // Scalar projection avoids loading a stale ViewingAppointment before room lock.
        UUID roomId = viewings.findRoomIdById(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Viewing not found"));
        Room lockedRoom = rooms.findForUpdateById(roomId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Room not found"));
        ViewingAppointment v = viewings.findForUpdate(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Viewing not found"));
        if (v.getStatus() != ViewingStatus.REQUESTED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Viewing already claimed or closed");
        }
        if (!v.getStartAt().isAfter(now())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Viewing time already passed");
        }
        if (!Boolean.TRUE.equals(lockedRoom.getPublished())
                || lockedRoom.getStatus() != RoomStatus.AVAILABLE) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Room no longer available");
        }
        if (viewings.countRoomOverlap(roomId, id, ViewingStatus.CONFIRMED,
                v.getStartAt(), v.getEndAt()) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Room viewing time conflict");
        }
        if (viewings.countStaffOverlap(actorId, id, ViewingStatus.CONFIRMED,
                v.getStartAt(), v.getEndAt()) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Staff already has another viewing");
        }
        v.claim(actorId);
        ViewingAppointment saved = viewings.saveAndFlush(v);
        notices.confirmed(saved, clock.instant());
        return map(saved);
    }

    @Transactional
    public ViewingResponse finish(UUID id, UUID actorId, boolean owner,
                                  ViewingStatus result, String notes) {
        ViewingAppointment v = viewings.findForUpdate(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Viewing not found"));
        if (v.getStatus() != ViewingStatus.CONFIRMED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only CONFIRMED viewings can be completed");
        }
        if (!owner && !actorId.equals(v.getStaffId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only assigned staff may update result");
        }
        if (result != ViewingStatus.COMPLETED && result != ViewingStatus.NO_SHOW) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Result must be COMPLETED or NO_SHOW");
        }
        if (notes != null && notes.length() > 1000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Notes too long");
        }
        LocalDateTime current = now();

        if (result == ViewingStatus.COMPLETED
                && current.isBefore(v.getStartAt())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Viewing result cannot be recorded before start time");
        }

        if (result == ViewingStatus.NO_SHOW
                && current.isBefore(v.getEndAt())) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Viewing result cannot be recorded before end time");
        }

        v.finish(result, notes, actorId);
        ViewingAppointment saved = viewings.saveAndFlush(v);
        notices.finished(saved, clock.instant());
        return map(saved);
    }

    /** Managers can close unclaimed requests, including overdue ones.
     * Confirmed appointments can only be cancelled before start by OWNER or the assigned handler.
     * Lock order matches claim: actor -> assignments -> viewing. No room state changes.
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ViewingResponse cancelByManager(UUID id, UUID actorId, boolean owner) {
        actorLocks.lock(actorId);
        var scope = owner ? List.<com.rental.property.entity.StaffPropertyAssignment>of()
                : assignments.lockByStaffId(actorId);
        ViewingAppointment v = viewings.findForUpdate(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Viewing not found"));
        if (!owner && scope.stream().noneMatch(a -> a.getProperty().getId().equals(v.getRoom().getProperty().getId()))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not assigned to this property");
        }
        if (v.getStatus() == ViewingStatus.CONFIRMED) {
            if (!owner && !actorId.equals(v.getStaffId())) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only assigned handler may cancel confirmed viewing");
            }
            if (!v.getStartAt().isAfter(now())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Use viewing result after start time");
            }
        } else if (v.getStatus() != ViewingStatus.REQUESTED) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Viewing already closed");
        }
        v.cancel(actorId);
        ViewingAppointment saved = viewings.saveAndFlush(v);
        notices.cancelledByManager(saved, clock.instant());
        return map(saved);
    }

    @Transactional
    public ViewingResponse cancel(UUID id, UUID customerId) {
        ViewingAppointment v = viewings.findForUpdate(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Viewing not found"));
        if (!customerId.equals(v.getCustomerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot cancel another user's viewing");
        }
        if (!OPEN.contains(v.getStatus()) || !v.getStartAt().isAfter(now())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Viewing cannot be canceled at this stage");
        }
        v.cancel(customerId);
        ViewingAppointment saved = viewings.saveAndFlush(v);
        notices.cancelled(saved, clock.instant());
        return map(saved);
    }
}
