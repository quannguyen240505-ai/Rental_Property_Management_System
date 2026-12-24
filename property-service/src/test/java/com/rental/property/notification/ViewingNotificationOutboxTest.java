package com.rental.property.notification;

import com.rental.property.entity.*;
import com.rental.property.repository.StaffPropertyAssignmentRepository;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ViewingNotificationOutboxTest {
    private ViewingAppointment fixture(UUID customer, UUID property) {
        var p = new Property(); var r = new Room();
        ReflectionTestUtils.setField(p, "id", property); p.setName("Demo");
        r.setProperty(p); r.setCode("A101");
        var v = new ViewingAppointment(r, customer, LocalDateTime.of(2026,12,15,14,0), LocalDateTime.of(2026,12,15,14,30));
        ReflectionTestUtils.setField(v, "id", UUID.randomUUID());
        return v;
    }

    @Test void cancellationTargetsOnlyAssignedManagersNotCustomer() {
        var jdbc = mock(JdbcTemplate.class);
        var assignments = mock(StaffPropertyAssignmentRepository.class);
        UUID property = UUID.randomUUID(), staff = UUID.randomUUID(), customer = UUID.randomUUID();
        var v = fixture(customer, property);
        v.cancel(customer);
        when(assignments.findByProperty_Id(property)).thenReturn(List.of(new StaffPropertyAssignment(staff,v.getRoom().getProperty())));
        new ViewingNotificationOutbox(jdbc, assignments).cancelled(v, Instant.now());
        verify(jdbc).update(anyString(), anyString(), eq(v.getId().toString()), eq(staff.toString()), eq("VIEWING_CANCELLED"), anyString(), anyString(), anyString(), anyString(), any(byte[].class));
        verify(jdbc).update(anyString(), anyString(), eq(v.getId().toString()), eq("OWNER"), eq("VIEWING_CANCELLED"), anyString(), anyString(), anyString(), isNull(), isNull());
        verifyNoMoreInteractions(jdbc);
    }

    @Test void completionAndNoShowTargetOnlyCustomer() {
        var jdbc = mock(JdbcTemplate.class);
        var assignments = mock(StaffPropertyAssignmentRepository.class);
        UUID customer = UUID.randomUUID(), actor = UUID.randomUUID();
        var outbox = new ViewingNotificationOutbox(jdbc, assignments);
        for (ViewingStatus result : List.of(ViewingStatus.COMPLETED, ViewingStatus.NO_SHOW)) {
            var v = fixture(customer, UUID.randomUUID());
            v.claim(actor); v.finish(result, "private notes not copied", actor);
            outbox.finished(v, Instant.now());
            verify(jdbc).update(anyString(), anyString(), eq(v.getId().toString()), eq(customer.toString()), eq("VIEWING_" + result.name()), anyString(), anyString(), argThat((String text) -> text.contains("15/12/2026 14:00") && !text.contains("private notes")), anyString(), any(byte[].class));
        }
        verifyNoInteractions(assignments);
        verifyNoMoreInteractions(jdbc);
    }

    @Test void stableEnvelopeUsesViewingAndRecipientIdentity() {
        UUID id = UUID.randomUUID(), recipient = UUID.randomUUID();
        var at = Instant.parse("2026-12-14T04:00:00Z");
        var body = ViewingNotificationOutbox.encode(id, "VIEWING_CONFIRMED", recipient, at, "Confirmed", "Room A101");
        var json = JsonMapper.builder().build().readTree(body);
        assertEquals(id.toString(), json.get("entityId").asText());
        assertEquals(recipient.toString(), json.get("recipientUserId").asText());
        assertEquals("VIEWING_CONFIRMED", json.get("eventType").asText());
        assertEquals(ViewingNotificationOutbox.eventId(id, "VIEWING_CONFIRMED", recipient).toString(), json.get("eventId").asText());
        assertNotEquals(ViewingNotificationOutbox.eventId(id, "VIEWING_REQUESTED", recipient), ViewingNotificationOutbox.eventId(id, "VIEWING_CONFIRMED", recipient));
        assertNotEquals(ViewingNotificationOutbox.eventId(id, "VIEWING_CONFIRMED", UUID.randomUUID()), ViewingNotificationOutbox.eventId(id, "VIEWING_CONFIRMED", recipient));
    }
    @Test void requestedReadsOnlyAssignedPropertyAndQueuesOwnerSeparately() {
        var jdbc = mock(JdbcTemplate.class);
        var assignments = mock(StaffPropertyAssignmentRepository.class);
        var p = new Property(); var r = new Room();
        UUID property = UUID.randomUUID(), staff = UUID.randomUUID(), id = UUID.randomUUID();
        ReflectionTestUtils.setField(p, "id", property); p.setName("Demo");
        r.setProperty(p); r.setCode("A101");
        var v = new ViewingAppointment(r, UUID.randomUUID(), LocalDateTime.of(2026,12,15,14,0), LocalDateTime.of(2026,12,15,14,30));
        ReflectionTestUtils.setField(v, "id", id);
        when(assignments.findByProperty_Id(property)).thenReturn(List.of(new StaffPropertyAssignment(staff,p),new StaffPropertyAssignment(staff,p)));
        new ViewingNotificationOutbox(jdbc, assignments).requested(v, Instant.parse("2026-12-14T04:00:00Z"));
        verify(assignments).findByProperty_Id(property); verifyNoMoreInteractions(assignments);
        verify(jdbc).update(anyString(), anyString(), eq(id.toString()), eq(staff.toString()), eq("VIEWING_REQUESTED"), anyString(), anyString(), anyString(), anyString(), any(byte[].class));
        verify(jdbc).update(anyString(), anyString(), eq(id.toString()), eq("OWNER"), eq("VIEWING_REQUESTED"), anyString(), anyString(), anyString(), isNull(), isNull());
    }
}
