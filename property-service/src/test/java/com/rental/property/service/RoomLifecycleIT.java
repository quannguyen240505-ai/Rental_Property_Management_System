package com.rental.property.service;

import com.rental.property.dto.request.*;
import com.rental.property.entity.*;
import com.rental.property.repository.*;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("mysql-it")
class RoomLifecycleIT {
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager txManager;
    @Autowired RoomLifecycleService service;
    @Autowired RoomHoldService roomHolds;
    @Autowired RoomContractEligibilityService eligibility;
    @Autowired RoomRepository rooms;
    @Autowired PropertyRepository properties;
    @Autowired ViewingAppointmentRepository viewings;
    @Autowired RoomHoldRepository holds;
    UUID propertyId, roomId, customer;
    static UUID id() { return UUID.randomUUID(); }
    @BeforeEach void fixture() {
        String expected = System.getenv().getOrDefault("LIFECYCLE_TEST_DB", "rental_property_test_db");
        assertTrue(expected.equals("rental_property_test_db")
                || expected.matches("rental_property_lifecycle_it_[0-9]{14}"));
        assertEquals(expected,jdbc.queryForObject("SELECT DATABASE()",String.class));
        Property p = new Property(); p.setName("Lifecycle IT"); p.setAddress("Test only");
        p = properties.saveAndFlush(p); propertyId=p.getId();
        roomId = newRoom(p,"A101").getId(); customer=id();
    }
    Room newRoom(Property p,String code) {
        Room r = new Room(); r.setProperty(p); r.setCode(code); r.setTitle(code); r.setMonthlyRent(1000000L);
        r.setPublished(true); return rooms.saveAndFlush(r);
    }
    OccupyRoomRequest request(UUID hold) { return new OccupyRoomRequest(id(),id(),propertyId,id(),customer,hold); }
    ReleaseRoomRequest release(OccupyRoomRequest req) { return new ReleaseRoomRequest(id(),req.contractId(),req.propertyId(),req.occupancyId()); }
    RoomStatus state() { return rooms.findById(roomId).orElseThrow().getStatus(); }
    long operations(OccupyRoomRequest req) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM room_lifecycle_operations WHERE occupancy_id=?",Long.class,req.occupancyId().toString());
    }
    void conflict(Runnable call) { assertEquals(409,assertThrows(ResponseStatusException.class,call::run).getStatusCode().value()); }
    RoomHold approved(boolean pastDeadline) {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        LocalDateTime deadline = pastDeadline ? now.minusMinutes(1) : now.plusHours(1);
        return approved(deadline, now.minusHours(1));
    }
    RoomHold approved(LocalDateTime deadline, LocalDateTime approvedAt) {
        Room r = rooms.findById(roomId).orElseThrow();
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        ViewingAppointment v = new ViewingAppointment(r,customer,now.minusHours(2),now.minusHours(1));
        UUID staff=id(); v.claim(staff); v.finish(ViewingStatus.COMPLETED,"IT",staff); v=viewings.saveAndFlush(v);
        RoomHold h = new RoomHold(r,v,staff,null,deadline);
        h.approve(id(),"IT-proof",approvedAt); h=holds.saveAndFlush(h);
        r.setStatus(RoomStatus.RESERVED); rooms.saveAndFlush(r); return h;
    }
    @Test void replayAckAndReleaseAreDurable() {
        var q=request(null); var occupied=service.occupy(roomId,q);
        assertEquals(RoomStatus.OCCUPIED,state()); assertEquals(occupied,service.occupy(roomId,q));
        var r=release(q); var released=service.release(roomId,r);
        assertEquals(RoomStatus.AVAILABLE,state()); assertEquals(released,service.release(roomId,r));
        assertEquals(occupied,service.occupy(roomId,q)); assertEquals(RoomStatus.AVAILABLE,state());
        assertEquals(2,operations(q));
    }
    @Test void oldReleaseAndNewOperationWithRetiredIdentityCannotChangeNewOccupancy() {
        var a=request(null); service.occupy(roomId,a); var release=release(a); var ack=service.release(roomId,release);
        var b=request(null); service.occupy(roomId,b);
        assertEquals(ack,service.release(roomId,release));
        conflict(()->service.release(roomId,release(a)));
        conflict(()->service.occupy(roomId,new OccupyRoomRequest(id(),a.contractId(),propertyId,a.occupancyId(),customer,null)));
        assertEquals(RoomStatus.OCCUPIED,state()); assertEquals(1,operations(b));
        service.release(roomId,release(b)); assertEquals(RoomStatus.AVAILABLE,state());
    }
    @Test void changedPayloadCannotReplay() {
        var q=request(null); service.occupy(roomId,q);
        conflict(()->service.occupy(roomId,new OccupyRoomRequest(q.operationId(),q.contractId(),propertyId,q.occupancyId(),id(),null)));
        conflict(()->service.release(roomId,new ReleaseRoomRequest(q.operationId(),q.contractId(),propertyId,q.occupancyId())));
        assertEquals(1,operations(q)); assertEquals(RoomStatus.OCCUPIED,state());
    }
    @Test void approvedHoldConsumedOnceAndWrongCustomerDenied() {
        var h=approved(false); var q=request(h.getId());
        conflict(()->service.occupy(roomId,new OccupyRoomRequest(q.operationId(),q.contractId(),propertyId,q.occupancyId(),id(),h.getId())));
        UUID otherRoom = newRoom(properties.findById(propertyId).orElseThrow(), "A104").getId();
        conflict(() -> service.occupy(otherRoom, q));
        conflict(() -> service.occupy(roomId,
                new OccupyRoomRequest(q.operationId(), q.contractId(), id(), q.occupancyId(), customer, h.getId())));
        assertEquals(RoomStatus.RESERVED,state()); assertEquals(0,operations(q));
        var ack=service.occupy(roomId,q); assertEquals(ack,service.occupy(roomId,q));
        assertEquals(RoomHoldStatus.CONSUMED,holds.findById(h.getId()).orElseThrow().getStatus());
        service.release(roomId,release(q)); assertEquals(RoomStatus.AVAILABLE,state());
        conflict(()->service.occupy(roomId,request(h.getId())));
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onTimeApprovalIsDraftEligibleBeforeAndAfterDeadline(boolean pastDeadline) {
        var hold = approved(pastDeadline);

        var result = eligibility.check(roomId);

        assertTrue(result.eligible());
        assertEquals(hold.getId(), result.holdId());
        assertEquals(customer, result.customerId());
    }

    @Test
    void onTimeApprovalCanBeConsumedAfterDeadlineAndReplayed() {
        var hold = approved(true);
        var request = request(hold.getId());

        var ack = service.occupy(roomId, request);

        assertEquals(RoomStatus.OCCUPIED, state());
        assertEquals(RoomHoldStatus.CONSUMED, holds.findById(hold.getId()).orElseThrow().getStatus());
        assertEquals(ack, service.occupy(roomId, request));
        assertEquals(1, operations(request));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void approvalAtOrAfterDeadlineCannotBeConsumed(int secondsLate) {
        var now = LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        var deadline = now.plusHours(1);
        var hold = approved(deadline, deadline.plusSeconds(secondsLate));
        var request = request(hold.getId());

        assertEquals("HOLD_EXPIRED", eligibility.check(roomId).reason());
        var failure = assertThrows(ResponseStatusException.class, () -> service.occupy(roomId, request));

        assertEquals(409, failure.getStatusCode().value());
        assertEquals("HOLD_IDENTITY_OR_EXPIRY_MISMATCH", failure.getReason());
        assertEquals(RoomStatus.RESERVED, state());
        assertEquals(RoomHoldStatus.APPROVED, holds.findById(hold.getId()).orElseThrow().getStatus());
        assertEquals(0, operations(request));
    }

    @ParameterizedTest
    @EnumSource(value = RoomHoldStatus.class, names = {"EXPIRED", "CANCELLED"})
    void finalizedHoldIsNotOfferedForDraftOrConsumed(RoomHoldStatus status) {
        var hold = approved(true);
        if (status == RoomHoldStatus.EXPIRED) {
            roomHolds.expire(hold.getId(), id(), "IT-resolution");
        } else {
            roomHolds.cancel(hold.getId(), id(), "IT-resolution");
        }
        var request = request(hold.getId());

        var result = eligibility.check(roomId);
        assertFalse(result.requiresHoldId());
        assertNull(result.holdId());
        conflict(() -> service.occupy(roomId, request));
        assertEquals(RoomStatus.AVAILABLE, state());
        assertEquals(status, holds.findById(hold.getId()).orElseThrow().getStatus());
        assertEquals(0, operations(request));
    }

    @Test void legacyOccupiedRoomCannotBeReleasedWithoutDurableOccupancy() {
        var request = request(null);
        var room = rooms.findById(roomId).orElseThrow();
        room.setStatus(RoomStatus.OCCUPIED);
        rooms.saveAndFlush(room);

        conflict(() -> service.release(roomId, release(request)));
        assertEquals(RoomStatus.OCCUPIED, state());
        assertEquals(0, operations(request));
    }
    @Test void availableRejectsHoldAndMissingTenant() {
        conflict(()->service.occupy(roomId,request(id())));
        var q=request(null);
        assertEquals(400,assertThrows(ResponseStatusException.class,()->service.occupy(roomId,
                new OccupyRoomRequest(q.operationId(),q.contractId(),propertyId,q.occupancyId(),null,null))).getStatusCode().value());
        assertEquals(RoomStatus.AVAILABLE,state()); assertEquals(0,operations(q));
    }
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void twoConcurrentOccupiesOneWins(boolean hasHold) throws Exception {
        UUID holdId = hasHold ? approved(true).getId() : null;
        var a=request(holdId); var b=request(holdId);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var gate=new CountDownLatch(1);
            Callable<Integer> first=()->attempt(gate,roomId,a);
            Callable<Integer> second=()->attempt(gate,roomId,b);
            var f=pool.submit(first); var g=pool.submit(second); gate.countDown();
            assertEquals(1,f.get(30,TimeUnit.SECONDS)+g.get(30,TimeUnit.SECONDS));
        }
        assertEquals(RoomStatus.OCCUPIED,state()); assertEquals(1,operations(a)+operations(b));
        if (holdId != null) {
            assertEquals(RoomHoldStatus.CONSUMED, holds.findById(holdId).orElseThrow().getStatus());
        }
    }
    @Test void globalOperationCollisionRollsBackOtherRoom() {
        UUID other=newRoom(properties.findById(propertyId).orElseThrow(),"A102").getId();
        var a=request(null); service.occupy(roomId,a);
        var b=new OccupyRoomRequest(a.operationId(),id(),propertyId,id(),customer,null);
        conflict(()->service.occupy(other,b));
        assertEquals(RoomStatus.AVAILABLE,rooms.findById(other).orElseThrow().getStatus());
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM room_occupancy_history WHERE occupancy_id=?",Long.class,b.occupancyId().toString()));
    }
    @Test void rollbackAfterAckConstructionRestoresRoomHoldAndAllowsSameRequestRetry() {
        var h=approved(true); var q=request(h.getId());
        var tx=new org.springframework.transaction.support.TransactionTemplate(txManager);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThrows(IllegalStateException.class,()->tx.executeWithoutResult(status->{
            service.occupy(roomId,q); throw new IllegalStateException("IT rollback");
        }));
        assertEquals(RoomStatus.RESERVED,state());
        assertEquals(RoomHoldStatus.APPROVED,holds.findById(h.getId()).orElseThrow().getStatus());
        assertEquals(0,operations(q));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM room_occupancy_history WHERE occupancy_id=?",Long.class,q.occupancyId().toString()));

        var ack = service.occupy(roomId, q);
        assertEquals(q.operationId(), ack.operationId());
        assertEquals(q.occupancyId(), ack.occupancyId());
        assertEquals(RoomHoldStatus.CONSUMED, holds.findById(h.getId()).orElseThrow().getStatus());
        assertEquals(1, operations(q));
    }
    @Test void concurrentOperationReuseAcrossRoomsCannotCommitTwoOccupancies() throws Exception {
        UUID other=newRoom(properties.findById(propertyId).orElseThrow(),"A103").getId();
        var a=request(null); var b=new OccupyRoomRequest(a.operationId(),id(),propertyId,id(),customer,null);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var gate=new CountDownLatch(1);
            var f=pool.submit(()->attempt(gate,roomId,a)); var g=pool.submit(()->attempt(gate,other,b));
            gate.countDown(); assertEquals(1,f.get(30,TimeUnit.SECONDS)+g.get(30,TimeUnit.SECONDS));
        }
        assertEquals(1,operations(a)+operations(b));
        long active=jdbc.queryForObject("SELECT COUNT(*) FROM room_occupancy_history WHERE occupancy_id IN (?,?)",Long.class,a.occupancyId().toString(),b.occupancyId().toString());
        assertEquals(1,active);
    }
    int attempt(CountDownLatch gate,UUID room,OccupyRoomRequest q) throws Exception {
        if(!gate.await(10,TimeUnit.SECONDS)) throw new AssertionError("Start timeout");
        try { service.occupy(room,q); return 1; }
        catch(ResponseStatusException ex) { assertEquals(409,ex.getStatusCode().value()); return 0; }
    }
}
