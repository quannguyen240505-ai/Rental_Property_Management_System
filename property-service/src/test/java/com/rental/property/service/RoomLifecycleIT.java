package com.rental.property.service;

import com.rental.property.dto.request.*;
import com.rental.property.entity.*;
import com.rental.property.repository.*;
import java.time.*;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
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
    RoomHold approved(boolean expired) {
        Room r = rooms.findById(roomId).orElseThrow();
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"));
        ViewingAppointment v = new ViewingAppointment(r,customer,now.minusHours(2),now.minusHours(1));
        UUID staff=id(); v.claim(staff); v.finish(ViewingStatus.COMPLETED,"IT",staff); v=viewings.saveAndFlush(v);
        RoomHold h = new RoomHold(r,v,staff,null,expired?now.minusMinutes(1):now.plusHours(1));
        h.approve(id(),"IT-proof",now.minusHours(1)); h=holds.saveAndFlush(h);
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
        assertEquals(RoomStatus.RESERVED,state()); assertEquals(0,operations(q));
        var ack=service.occupy(roomId,q); assertEquals(ack,service.occupy(roomId,q));
        assertEquals(RoomHoldStatus.CONSUMED,holds.findById(h.getId()).orElseThrow().getStatus());
        service.release(roomId,release(q)); assertEquals(RoomStatus.AVAILABLE,state());
        conflict(()->service.occupy(roomId,request(h.getId())));
    }
    @Test void expiredHoldAndLegacyOccupiedRoomFailClosed() {
        var h=approved(true); var q=request(h.getId()); conflict(()->service.occupy(roomId,q));
        assertEquals(RoomHoldStatus.APPROVED,holds.findById(h.getId()).orElseThrow().getStatus());
        var r=rooms.findById(roomId).orElseThrow(); r.setStatus(RoomStatus.OCCUPIED); rooms.saveAndFlush(r);
        conflict(()->service.release(roomId,release(q))); assertEquals(RoomStatus.OCCUPIED,state()); assertEquals(0,operations(q));
    }
    @Test void availableRejectsHoldAndMissingTenant() {
        conflict(()->service.occupy(roomId,request(id())));
        var q=request(null);
        assertEquals(400,assertThrows(ResponseStatusException.class,()->service.occupy(roomId,
                new OccupyRoomRequest(q.operationId(),q.contractId(),propertyId,q.occupancyId(),null,null))).getStatusCode().value());
        assertEquals(RoomStatus.AVAILABLE,state()); assertEquals(0,operations(q));
    }
    @Test void twoConcurrentOccupiesOneWins() throws Exception {
        var a=request(null); var b=request(null);
        try (var pool=Executors.newFixedThreadPool(2)) {
            var gate=new CountDownLatch(1);
            Callable<Integer> first=()->attempt(gate,roomId,a);
            Callable<Integer> second=()->attempt(gate,roomId,b);
            var f=pool.submit(first); var g=pool.submit(second); gate.countDown();
            assertEquals(1,f.get(30,TimeUnit.SECONDS)+g.get(30,TimeUnit.SECONDS));
        }
        assertEquals(RoomStatus.OCCUPIED,state()); assertEquals(1,operations(a)+operations(b));
    }
    @Test void globalOperationCollisionRollsBackOtherRoom() {
        UUID other=newRoom(properties.findById(propertyId).orElseThrow(),"A102").getId();
        var a=request(null); service.occupy(roomId,a);
        var b=new OccupyRoomRequest(a.operationId(),id(),propertyId,id(),customer,null);
        conflict(()->service.occupy(other,b));
        assertEquals(RoomStatus.AVAILABLE,rooms.findById(other).orElseThrow().getStatus());
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM room_occupancy_history WHERE occupancy_id=?",Long.class,b.occupancyId().toString()));
    }
    @Test void rollbackAfterAckConstructionRestoresRoomHoldAndLedger() {
        var h=approved(false); var q=request(h.getId());
        var tx=new org.springframework.transaction.support.TransactionTemplate(txManager);
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        assertThrows(IllegalStateException.class,()->tx.executeWithoutResult(status->{
            service.occupy(roomId,q); throw new IllegalStateException("IT rollback");
        }));
        assertEquals(RoomStatus.RESERVED,state());
        assertEquals(RoomHoldStatus.APPROVED,holds.findById(h.getId()).orElseThrow().getStatus());
        assertEquals(0,operations(q));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM room_occupancy_history WHERE occupancy_id=?",Long.class,q.occupancyId().toString()));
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
