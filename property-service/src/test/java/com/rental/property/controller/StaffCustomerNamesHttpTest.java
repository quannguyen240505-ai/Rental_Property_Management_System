package com.rental.property.controller;

import com.rental.property.auth.AuthIntrospectionClient;
import com.rental.property.auth.PropertyAccessService;
import com.rental.property.auth.PropertyApiSecurityInterceptor;
import com.rental.property.auth.dto.TokenIntrospectionResponse;
import com.rental.property.dto.response.RoomHoldResponse;
import com.rental.property.dto.response.ViewingResponse;
import com.rental.property.entity.Property;
import com.rental.property.entity.RoomHoldStatus;
import com.rental.property.entity.RoomStatus;
import com.rental.property.entity.StaffPropertyAssignment;
import com.rental.property.entity.ViewingStatus;
import com.rental.property.integration.AuthCustomerNames;
import com.rental.property.repository.StaffPropertyAssignmentRepository;
import com.rental.property.service.RoomHoldService;
import com.rental.property.service.ViewingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class StaffCustomerNamesHttpTest {
    private static final String STAFF_TOKEN = "Bearer staff-fixture";
    private static final String CUSTOMER_TOKEN = "Bearer customer-fixture";
    private final ViewingService viewings = mock(ViewingService.class);
    private final RoomHoldService holds = mock(RoomHoldService.class);
    private final StaffPropertyAssignmentRepository assignments = mock(StaffPropertyAssignmentRepository.class);
    private final AuthIntrospectionClient introspection = mock(AuthIntrospectionClient.class);
    private final AuthCustomerNames names = mock(AuthCustomerNames.class);
    private final UUID staff = UUID.randomUUID(), propertyId = UUID.randomUUID(), customer = UUID.randomUUID();
    private final UUID viewingId = UUID.randomUUID(), holdId = UUID.randomUUID();
    private MockMvc mvc;

    @BeforeEach void setup() {
        var access = new PropertyAccessService(assignments);
        mvc = MockMvcBuilders.standaloneSetup(
                new ViewingController(viewings, access, names), new RoomHoldController(holds, access, names))
                .addInterceptors(new PropertyApiSecurityInterceptor(introspection)).build();
        when(introspection.introspectBearerToken(STAFF_TOKEN)).thenReturn(
                new TokenIntrospectionResponse(true, staff, "staff", "STAFF", Instant.now().plusSeconds(60)));
        when(introspection.introspectBearerToken(CUSTOMER_TOKEN)).thenReturn(
                new TokenIntrospectionResponse(true, customer, "customer", "CUSTOMER", Instant.now().plusSeconds(60)));
        var moment = LocalDateTime.of(2031, 1, 2, 9, 0);
        UUID room = UUID.randomUUID();
        when(viewings.get(viewingId)).thenReturn(new ViewingResponse(viewingId, room, propertyId, customer, staff,
                ViewingStatus.COMPLETED, moment, moment.plusMinutes(30), null, moment, moment));
        when(holds.get(holdId)).thenReturn(new RoomHoldResponse(holdId, viewingId, room, propertyId, customer, staff,
                null, moment.plusDays(1), RoomHoldStatus.PENDING_VERIFICATION, RoomStatus.RESERVED_PENDING, null,
                null, null, null, null, null, moment, moment));
    }

    @Test void onlyAssignedStaffGetNamesInListAndDirectReads() throws Exception {
        when(assignments.existsByStaffIdAndProperty_Id(staff, propertyId)).thenReturn(true);
        var property = mock(Property.class);
        when(property.getId()).thenReturn(propertyId);
        var assignment = mock(StaffPropertyAssignment.class);
        when(assignment.getProperty()).thenReturn(property);
        when(assignments.findByStaffId(staff)).thenReturn(List.of(assignment));
        when(names.read(List.of(customer))).thenReturn(Map.of(customer, "QA customer"));
        var viewing = viewings.get(viewingId);
        var hold = holds.get(holdId);
        when(viewings.managed(false, List.of(propertyId))).thenReturn(List.of(viewing));
        when(holds.byProperty(propertyId)).thenReturn(List.of(hold));

        mvc.perform(get("/api/viewings/manage").header("Authorization", STAFF_TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].customerName").value("QA customer"));
        mvc.perform(get("/api/room-holds").param("propertyId", propertyId.toString()).header("Authorization", STAFF_TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].customerName").value("QA customer"));
        for (String path : List.of("/api/viewings/" + viewingId, "/api/room-holds/" + holdId)) {
            mvc.perform(get(path).header("Authorization", STAFF_TOKEN))
                    .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.customerName").value("QA customer"))
                    .andExpect(jsonPath("$.customerEmail").doesNotExist())
                    .andExpect(jsonPath("$.customerPhone").doesNotExist());
        }
        verify(names, times(4)).read(List.of(customer));
    }

    @Test void rejectsDirectReadsOutsideAssignmentBeforeLookingUpNames() throws Exception {
        mvc.perform(get("/api/viewings/" + viewingId).header("Authorization", STAFF_TOKEN))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/room-holds/" + holdId).header("Authorization", STAFF_TOKEN))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/room-holds").param("propertyId", propertyId.toString()).header("Authorization", STAFF_TOKEN))
                .andExpect(status().isForbidden());
        verifyNoInteractions(names);
    }

    @Test void unassignedStaffCannotListAndCustomerReadDoesNotRequestTheProjection() throws Exception {
        when(assignments.findByStaffId(staff)).thenReturn(List.of());
        mvc.perform(get("/api/viewings/manage").header("Authorization", STAFF_TOKEN))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/viewings/available").header("Authorization", STAFF_TOKEN))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/viewings/" + viewingId).header("Authorization", CUSTOMER_TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.customerName").doesNotExist());
        mvc.perform(get("/api/room-holds/" + holdId).header("Authorization", CUSTOMER_TOKEN))
                .andExpect(status().isOk()).andExpect(jsonPath("$.customerName").doesNotExist());
        verifyNoInteractions(names);
    }
}
