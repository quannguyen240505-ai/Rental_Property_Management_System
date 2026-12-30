package com.rental.property.service;

import com.rental.property.auth.AuthIntrospectionClient;
import com.rental.property.auth.dto.TokenIntrospectionResponse;
import com.rental.property.dto.request.CreateRoomHoldRequest;
import com.rental.property.dto.response.ApprovalReadinessResponse.Reason;
import com.rental.property.integration.RoomHoldDepositClient;
import com.rental.property.integration.RoomHoldDepositClient.Receipt;
import com.rental.property.integration.RoomHoldDepositClient.Status;
import com.rental.property.dto.request.UpdateRoomRequest;
import com.rental.property.entity.Property;
import com.rental.property.entity.Room;
import com.rental.property.entity.RoomHold;
import com.rental.property.entity.RoomHoldStatus;
import com.rental.property.entity.RoomStatus;
import com.rental.property.entity.ViewingAppointment;
import com.rental.property.entity.ViewingStatus;
import com.rental.property.repository.PropertyRepository;
import com.rental.property.repository.RoomHoldRepository;
import com.rental.property.repository.RoomRepository;
import com.rental.property.repository.ViewingAppointmentRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataAccessException;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@ActiveProfiles("mysql-it")
class RoomHoldConcurrencyMySqlIT {
    @Autowired RoomHoldService service;
    @Autowired RoomService roomService;
    @Autowired PropertyRepository properties;
    @Autowired RoomRepository rooms;
    @Autowired ViewingAppointmentRepository viewings;
    @Autowired RoomHoldRepository holds;
    @Autowired JdbcTemplate jdbc;
    @Autowired WebApplicationContext web;
    @MockitoBean RoomHoldDepositClient deposits;
    @MockitoBean AuthIntrospectionClient auth;

    private UUID propertyId;
    private final List<UUID> customers = new ArrayList<>();
    private final LocalDateTime start = LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh"))
            .plusDays(3).withSecond(0).withNano(0);
    private final UUID staff = UUID.randomUUID();
    private final UUID owner = UUID.randomUUID();

    private enum Outcome { SUCCESS, CONFLICT }

    @BeforeEach
    void setUp() {
        assertEquals("rental_property_test_db", jdbc.queryForObject("SELECT DATABASE()", String.class),
                "Never run concurrency IT on main database");
        Property p = new Property();
        p.setName("Room Hold Concurrency IT");
        p.setAddress("Integration Test Only");
        propertyId = properties.saveAndFlush(p).getId();
    }

    @AfterEach
    void cleanUp() {
        if (propertyId == null) return;
        holds.deleteAll(holds.findByRoom_Property_IdOrderByCreatedAtDesc(propertyId));
        for (UUID customer : customers) {
            viewings.deleteAll(viewings.findByCustomerIdOrderByCreatedAtDesc(customer));
        }
        rooms.deleteAll(rooms.findByProperty_IdOrderByCodeAsc(propertyId));
        properties.deleteById(propertyId);
    }

    private Room newRoom(String code) {
        Room r = new Room();
        r.setProperty(properties.findById(propertyId).orElseThrow());
        r.setCode(code);
        r.setTitle(code);
        r.setMonthlyRent(2_000_000L);
        r.setStatus(RoomStatus.AVAILABLE);
        r.setPublished(true);
        return rooms.saveAndFlush(r);
    }

    private ViewingAppointment completed(Room room) {
        UUID customer = UUID.randomUUID();
        customers.add(customer);
        ViewingAppointment v = new ViewingAppointment(room, customer, start, start.plusMinutes(45));
        v.claim(staff);
        v.finish(ViewingStatus.COMPLETED, "Viewing complete", staff);
        return viewings.saveAndFlush(v);
    }

    private CreateRoomHoldRequest request(ViewingAppointment viewing, String reference) {
        return new CreateRoomHoldRequest(viewing.getId(), reference,
                LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh")).plusHours(1));
    }

    private RoomHold createHold(Room room, String receipt) {
        ViewingAppointment viewing = completed(room);
        var response = service.create(request(viewing, receipt), owner, false);
        return holds.findById(response.id()).orElseThrow();
    }

    private static Outcome classify(Callable<?> call) throws Exception {
        try {
            call.call();
            return Outcome.SUCCESS;
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() == 409) return Outcome.CONFLICT;
            throw ex;
        }
    }

    private static List<Outcome> race(Callable<?> first, Callable<?> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<Outcome> a = () -> {
            ready.countDown();
            if (!go.await(10, TimeUnit.SECONDS)) throw new AssertionError("Start timeout");
            return classify(first);
        };
        Callable<Outcome> b = () -> {
            ready.countDown();
            if (!go.await(10, TimeUnit.SECONDS)) throw new AssertionError("Start timeout");
            return classify(second);
        };
        try {
            Future<Outcome> f1 = pool.submit(a);
            Future<Outcome> f2 = pool.submit(b);
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            return List.of(f1.get(30, TimeUnit.SECONDS), f2.get(30, TimeUnit.SECONDS));
        } finally {
            go.countDown();
            pool.shutdownNow();
        }
    }

    private static void oneWins(List<Outcome> outcomes) {
        assertEquals(1, outcomes.stream().filter(x -> x == Outcome.SUCCESS).count());
        assertEquals(1, outcomes.stream().filter(x -> x == Outcome.CONFLICT).count());
    }

    @Test
    void twoViewingsSameRoom_onlyOneHoldCreated() throws Exception {
        Room room = newRoom("H101");
        ViewingAppointment first = completed(room);
        ViewingAppointment second = completed(room);
        oneWins(race(
                () -> service.create(request(first, "REC-H101-A"), owner, false),
                () -> service.create(request(second, "REC-H101-B"), owner, false)));
        assertEquals(1, holds.findByRoom_Property_IdOrderByCreatedAtDesc(propertyId).size());
        assertEquals(RoomStatus.RESERVED_PENDING, rooms.findById(room.getId()).orElseThrow().getStatus());
    }


@Test
void receiptFreeHoldsCanBeCreatedForDifferentRooms() {
    Room firstRoom = newRoom("H-NO-RECEIPT-1");
    Room secondRoom = newRoom("H-NO-RECEIPT-2");
    var first = service.create(request(completed(firstRoom), null), owner, false);
    var second = service.create(request(completed(secondRoom), null), owner, false);
    assertNull(first.receiptReference());
    assertNull(second.receiptReference());
    assertEquals(RoomHoldStatus.PENDING_VERIFICATION, first.status());
    assertEquals(RoomHoldStatus.PENDING_VERIFICATION, second.status());
    assertEquals(2, holds.findByRoom_Property_IdOrderByCreatedAtDesc(propertyId).size());
    assertTrue(service.depositEligibility(first.id()).eligible());
    assertTrue(service.depositEligibility(second.id()).eligible());
}

    @Test
    void sameReceiptDifferentRooms_failedRoomRemainsAvailable() throws Exception {
        Room roomA = newRoom("H102");
        Room roomB = newRoom("H103");
        ViewingAppointment first = completed(roomA);
        ViewingAppointment second = completed(roomB);
        oneWins(race(
                () -> service.create(request(first, "REC-SHARED"), owner, false),
                () -> service.create(request(second, "REC-SHARED"), owner, false)));
        assertEquals(1, holds.findByRoom_Property_IdOrderByCreatedAtDesc(propertyId).size());
        long available = List.of(rooms.findById(roomA.getId()).orElseThrow(),
                rooms.findById(roomB.getId()).orElseThrow()).stream()
                .filter(r -> r.getStatus() == RoomStatus.AVAILABLE).count();
        assertEquals(1, available, "Rejected receipt must roll back the failed room update");
    }

    @Test
    void twoApprovalsSameHold_onlyOneSucceeds() throws Exception {
        Room room = newRoom("H104");
        RoomHold hold = createHold(room, "REC-H104");
        String proof = "DC-race";
        evidence(hold, room, proof);
        oneWins(race(
                () -> service.approve(hold.getId(), owner, proof),
                () -> service.approve(hold.getId(), owner, proof)));
        var approved = holds.findById(hold.getId()).orElseThrow();
        assertEquals(RoomHoldStatus.APPROVED, approved.getStatus());
        assertEquals(proof, approved.getVerificationReference());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> service.approve(hold.getId(), owner, proof)).getStatusCode().value());
        var replayed = holds.findById(hold.getId()).orElseThrow();
        assertEquals(approved.getApprovedAt(), replayed.getApprovedAt());
        assertEquals(approved.getVerificationReference(), replayed.getVerificationReference());
        verify(deposits, times(1)).read(hold.getId());
        assertEquals(RoomStatus.RESERVED, rooms.findById(room.getId()).orElseThrow().getStatus());
    }

    @Test
    void approveAndCancelAtOnce_noInternalErrorAndRoomConsistent() throws Exception {
        Room room = newRoom("H105");
        RoomHold hold = createHold(room, "REC-H105");
        evidence(hold, room, "PROOF-105");
        List<Outcome> outcomes = race(
                () -> service.approve(hold.getId(), owner, "PROOF-105"),
                () -> service.cancel(hold.getId(), owner, "RESOLUTION-105"));
        // If approve commits first, cancel may then legally close the approved hold.
        assertTrue(outcomes.stream().anyMatch(o -> o == Outcome.SUCCESS));
        RoomHold fresh = holds.findById(hold.getId()).orElseThrow();
        RoomStatus actual = rooms.findById(room.getId()).orElseThrow().getStatus();
        if (fresh.getStatus() == RoomHoldStatus.APPROVED) {
            assertEquals(RoomStatus.RESERVED, actual);
        } else {
            assertEquals(RoomHoldStatus.CANCELLED, fresh.getStatus());
            assertEquals(RoomStatus.AVAILABLE, actual);
        }
    }

    @Test
    void roomUpdateFailureRollsBackAlreadyFlushedHoldAndAllowsRetry() {
        Room room = newRoom("H-APPROVAL-ROLLBACK");
        RoomHold hold = createHold(room, null);
        String proof = "DC-rollback";
        evidence(hold, room, proof);
        String roomHex = room.getId().toString().replace("-", "");
        String holdHex = hold.getId().toString().replace("-", "");
        String trigger = "reject_hold_approval_" + holdHex;
        String roomQuery = "SELECT * FROM rooms WHERE id = UNHEX(?)";
        String holdQuery = "SELECT * FROM room_holds WHERE id = UNHEX(?)";
        var roomBefore = jdbc.queryForMap(roomQuery, roomHex);
        var holdBefore = jdbc.queryForMap(holdQuery, holdHex);

        // The trigger distinguishes the expected failure from a room write before the hold flush.
        jdbc.execute("""
                CREATE TRIGGER %s BEFORE UPDATE ON rooms FOR EACH ROW
                BEGIN
                    IF NEW.id = UNHEX('%s') AND NEW.status = 'RESERVED' THEN
                        IF EXISTS (SELECT 1 FROM room_holds WHERE id = UNHEX('%s')
                                AND status = 'APPROVED' AND approved_at IS NOT NULL
                                AND approved_by IS NOT NULL AND verification_reference = 'DC-rollback') THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'QA_ROOM_WRITE_AFTER_HOLD_FLUSH';
                        ELSE
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'QA_ROOM_WRITE_BEFORE_HOLD_FLUSH';
                        END IF;
                    END IF;
                END
                """.formatted(trigger, roomHex, holdHex));
        try {
            var failure = assertThrows(DataAccessException.class, () -> service.approve(hold.getId(), owner, proof));
            var sql = assertInstanceOf(SQLException.class, NestedExceptionUtils.getMostSpecificCause(failure));
            assertEquals("45000", sql.getSQLState());
            assertTrue(sql.getMessage().contains("QA_ROOM_WRITE_AFTER_HOLD_FLUSH"));
            assertUnchangedRow(holdBefore, jdbc.queryForMap(holdQuery, holdHex));
            assertUnchangedRow(roomBefore, jdbc.queryForMap(roomQuery, roomHex));
            assertPending(hold, room);
        } finally {
            jdbc.execute("DROP TRIGGER " + trigger);
        }

        assertEquals(RoomHoldStatus.APPROVED, service.approve(hold.getId(), owner, proof).status());
        assertEquals(RoomStatus.RESERVED, rooms.findById(room.getId()).orElseThrow().getStatus());
    }

    private void assertUnchangedRow(Map<String, Object> before, Map<String, Object> after) {
        assertEquals(before.keySet(), after.keySet());
        before.forEach((column, value) ->
                assertTrue(Objects.deepEquals(value, after.get(column)), "Column changed after rollback: " + column));
    }

    private void evidence(RoomHold hold, Room room, String proof) {
        when(deposits.read(hold.getId())).thenReturn(Optional.of(new Receipt(UUID.randomUUID(), proof, hold.getId(),
                propertyId, room.getId(), hold.getCustomerId(), 1L, Status.OWNER_VERIFIED, true, Reason.ELIGIBLE)));
    }

    private void assertPending(RoomHold hold, Room room) {
        var pending = holds.findById(hold.getId()).orElseThrow();
        assertEquals(RoomHoldStatus.PENDING_VERIFICATION, pending.getStatus());
        assertNull(pending.getVerificationReference());
        assertNull(pending.getApprovedAt());
        assertNull(pending.getApprovedBy());
        assertEquals(RoomStatus.RESERVED_PENDING, rooms.findById(room.getId()).orElseThrow().getStatus());
    }

    @Test
    void publicApprovalRequiresVerifiedOwnerOnEveryRequest() throws Exception {
        Room room = newRoom("H-AUTH-APPROVAL");
        RoomHold hold = createHold(room, null);
        when(auth.introspectBearerToken(null)).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        when(auth.introspectBearerToken("Bearer invalid")).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(web).build();
        for (String token : new String[]{"", "invalid", "STAFF", "CUSTOMER"}) {
            var request = post("/api/room-holds/{id}/approve", hold.getId())
                    .header("X-User-Role", "OWNER")
                    .header("X-User-Id", owner.toString())
                    .contentType("application/json").content("""
                            {"verificationReference":"DC-valid"}
                            """);
            if (!token.isEmpty()) request.header("Authorization", "Bearer " + token);
            if ("STAFF".equals(token) || "CUSTOMER".equals(token)) {
                when(auth.introspectBearerToken("Bearer " + token))
                        .thenReturn(new TokenIntrospectionResponse(true, UUID.randomUUID(), "test", token, null));
            }
            mvc.perform(request).andExpect(status().is(token.isEmpty() || token.equals("invalid") ? 401 : 403));
            assertPending(hold, room);
        }
        verifyNoInteractions(deposits);
        when(auth.introspectBearerToken("Bearer owner"))
                .thenReturn(new TokenIntrospectionResponse(true, owner, "test", "OWNER", null));
        evidence(hold, room, "DC-valid");
        mvc.perform(post("/api/room-holds/{id}/approve", hold.getId())
                .header("Authorization", "Bearer owner")
                .contentType("application/json")
                .content("""
                        {"verificationReference":"DC-valid"}
                        """))
                .andExpect(status().isOk());
        var approved = holds.findById(hold.getId()).orElseThrow();
        assertEquals(RoomHoldStatus.APPROVED, approved.getStatus());
        assertEquals(owner, approved.getApprovedBy());
        assertEquals("DC-valid", approved.getVerificationReference());
        assertEquals(RoomStatus.RESERVED, rooms.findById(room.getId()).orElseThrow().getStatus());
    }

    @Test
    void paymentFailuresAndCancellationBeforeEvidenceLeaveHoldRetryable() {
        Room room = newRoom("H-PAY-APPROVAL");
        RoomHold hold = createHold(room, null);
        String proof = "DC-retryable";
        when(deposits.read(hold.getId())).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new Receipt(UUID.randomUUID(), proof, hold.getId(), propertyId, room.getId(),
                        hold.getCustomerId(), 1L, Status.CANCELLED, false, Reason.RECEIPT_NOT_USABLE)));
        for (int expected : new int[]{503, 409, 409}) {
            assertEquals(expected, assertThrows(ResponseStatusException.class,
                    () -> service.approve(hold.getId(), owner, proof)).getStatusCode().value());
            assertPending(hold, room);
        }
        reset(deposits);
        evidence(hold, room, proof);
        assertEquals(RoomHoldStatus.APPROVED, service.approve(hold.getId(), owner, proof).status());
        assertEquals(RoomStatus.RESERVED, rooms.findById(room.getId()).orElseThrow().getStatus());
    }

    @Test
    void readinessRequiresOwnerAndDoesNotAuthorizeAChangedReceiptForPost() throws Exception {
        Room room = newRoom("H-READINESS");
        RoomHold hold = createHold(room, null);
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(web).build();
        String path = "/api/room-holds/" + hold.getId();
        when(auth.introspectBearerToken(null)).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        when(auth.introspectBearerToken("Bearer invalid")).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        when(auth.introspectBearerToken("Bearer down")).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        mvc.perform(get(path + "/approval-readiness")).andExpect(status().isUnauthorized());
        mvc.perform(get(path + "/approval-readiness").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(path + "/approval-readiness").header("Authorization", "Bearer down"))
                .andExpect(status().isServiceUnavailable());
        for (String role : List.of("STAFF", "CUSTOMER")) {
            when(auth.introspectBearerToken("Bearer " + role))
                    .thenReturn(new TokenIntrospectionResponse(true, UUID.randomUUID(), "test", role, null));
            mvc.perform(get(path + "/approval-readiness").header("Authorization", "Bearer " + role))
                    .andExpect(status().isForbidden());
        }
        verifyNoInteractions(deposits);
        when(auth.introspectBearerToken("Bearer owner"))
                .thenReturn(new TokenIntrospectionResponse(true, owner, "test", "OWNER", null));
        when(deposits.read(hold.getId())).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(new Receipt(UUID.randomUUID(), "DC-now", hold.getId(), propertyId,
                        room.getId(), hold.getCustomerId(), 1L, Status.OWNER_VERIFIED, true, Reason.ELIGIBLE)))
                .thenReturn(Optional.of(new Receipt(UUID.randomUUID(), "DC-now", hold.getId(), propertyId,
                        room.getId(), hold.getCustomerId(), 1L, Status.CANCELLED, false, Reason.RECEIPT_NOT_USABLE)));
        var read = get(path + "/approval-readiness").header("Authorization", "Bearer owner");
        mvc.perform(read).andExpect(status().isServiceUnavailable());
        mvc.perform(read).andExpect(status().isOk())
                .andExpect(jsonPath("$.eligible").value(false))
                .andExpect(jsonPath("$.reasonCode").value("RECEIPT_NOT_FOUND"))
                .andExpect(jsonPath("$.verificationReference").doesNotHaveJsonPath());
        mvc.perform(read).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.eligible").value(true))
                .andExpect(jsonPath("$.reasonCode").value("ELIGIBLE"))
                .andExpect(jsonPath("$.verificationReference").value("DC-now"));
        assertPending(hold, room);
        mvc.perform(post(path + "/approve").header("Authorization", "Bearer owner")
                        .contentType("application/json").content("""
                                {"verificationReference":"DC-now"}
                                """))
                .andExpect(status().isConflict());
        assertPending(hold, room);
    }

    @Test
    void cancelAndExpireAtOnce_onlyOneTerminalTransition() throws Exception {
        Room room = newRoom("H106");
        RoomHold hold = createHold(room, "REC-H106");
        // Deliberately expire this test hold; no sleep or production schedule changes.
        // UUID stored in MySQL BINARY(16) follows Hibernate's standard 16-byte UUID mapping.
        byte[] id = java.nio.ByteBuffer.allocate(16)
                .putLong(hold.getId().getMostSignificantBits())
                .putLong(hold.getId().getLeastSignificantBits()).array();
        jdbc.update("UPDATE room_holds SET expires_at = ? WHERE id = ?",
                LocalDateTime.now(ZoneId.of("Asia/Ho_Chi_Minh")).minusMinutes(1), id);
        oneWins(race(
                () -> service.cancel(hold.getId(), owner, "RESOLUTION-106"),
                () -> service.expire(hold.getId(), owner, "EXPIRED-106")));
        RoomHold fresh = holds.findById(hold.getId()).orElseThrow();
        assertTrue(fresh.getStatus() == RoomHoldStatus.CANCELLED
                || fresh.getStatus() == RoomHoldStatus.EXPIRED);
        assertEquals(RoomStatus.AVAILABLE, rooms.findById(room.getId()).orElseThrow().getStatus());
    }

    /** Both operations must take the same room lock, so a metadata UPDATE cannot
     * write stale status/published values over a committed room reservation.
     */
    @Test
    void updateRoomAndCreateHoldAtOnce_preservesMetadataAndReservedStatus() throws Exception {
        Room room = newRoom("H-RACE-UPD");
        ViewingAppointment viewing = completed(room);
        UpdateRoomRequest update = new UpdateRoomRequest("H-RACE-UPD",
                "Updated while holding", "No lost status", 2,
                new BigDecimal("23.50"), 2300000L);
        List<Outcome> outcomes = race(
                () -> roomService.updateRoom(room.getId(), update),
                () -> service.create(request(viewing, null), owner, false));
        assertEquals(2, outcomes.stream().filter(x -> x == Outcome.SUCCESS).count());
        Room fresh = rooms.findById(room.getId()).orElseThrow();
        assertEquals("Updated while holding", fresh.getTitle());
        assertEquals("No lost status", fresh.getDescription());
        assertEquals(RoomStatus.RESERVED_PENDING, fresh.getStatus());
        assertEquals(1, holds.findByRoom_Property_IdOrderByCreatedAtDesc(propertyId).size());
    }

    /** Publishing state must be guarded by the same room-level mutex as creating a Hold. */
    @Test
    void unpublishAndCreateHoldAtOnce_roomIsReservedAndHidden() throws Exception {
        Room room = newRoom("H-RACE-PUB");
        ViewingAppointment viewing = completed(room);
        List<Outcome> outcomes = race(
                () -> roomService.setRoomPublished(room.getId(), false),
                () -> service.create(request(viewing, null), owner, false));
        assertEquals(2, outcomes.stream().filter(x -> x == Outcome.SUCCESS).count());
        Room fresh = rooms.findById(room.getId()).orElseThrow();
        assertEquals(RoomStatus.RESERVED_PENDING, fresh.getStatus());
        assertEquals(false, fresh.getPublished());
        assertEquals(1, holds.findByRoom_Property_IdOrderByCreatedAtDesc(propertyId).size());
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> roomService.getPublicRoomById(room.getId())).getStatusCode().value());
    }

    @Test
    void publishAfterRoomHeld_rejectedWithoutChangingRoomStatus() {
        Room room = newRoom("H-HELD-PUB");
        createHold(room, null);
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> roomService.setRoomPublished(room.getId(), true)).getStatusCode().value());
        assertEquals(RoomStatus.RESERVED_PENDING, rooms.findById(room.getId()).orElseThrow().getStatus());
    }
}
