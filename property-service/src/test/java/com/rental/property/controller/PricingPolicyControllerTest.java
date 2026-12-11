package com.rental.property.controller;

import com.rental.property.auth.PropertyAccessService;
import com.rental.property.repository.StaffPropertyAssignmentRepository;
import com.rental.property.service.PricingPolicyService;
import com.rental.property.dto.PricingContract;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PricingPolicyControllerTest {
    private final StaffPropertyAssignmentRepository assignments = mock(StaffPropertyAssignmentRepository.class);
    private final PricingPolicyService service = mock(PricingPolicyService.class);
    private final PricingPolicyController controller = new PricingPolicyController(service, new PropertyAccessService(assignments));
    private final UUID id = UUID.randomUUID(), actor = UUID.randomUUID();
    private final LocalDate from = LocalDate.of(2099, 1, 1), to = from.plusMonths(1);
    private MockHttpServletRequest request(String role) {
        var r = new MockHttpServletRequest(); r.setAttribute("authenticatedRole", role); r.setAttribute("authenticatedUserId", actor); return r;
    }
    @Test void ownerReads() { controller.read(id, from, to, request("OWNER")); verify(service).read(id, from, to); }
    @Test void assignedStaffReads() { when(assignments.existsByStaffIdAndProperty_Id(actor,id)).thenReturn(true); controller.read(id, from, to, request("STAFF")); verify(service).read(id, from, to); }
    @Test void outsideStaffForbidden() { assertEquals(403, assertThrows(ResponseStatusException.class, () -> controller.read(id, from, to, request("STAFF"))).getStatusCode().value()); verifyNoInteractions(service); }
    @Test void customerForbidden() { assertEquals(403, assertThrows(ResponseStatusException.class, () -> controller.read(id, from, to, request("CUSTOMER"))).getStatusCode().value()); verifyNoInteractions(service); }
    @Test void tenantForbidden() { assertEquals(403, assertThrows(ResponseStatusException.class, () -> controller.read(id, from, to, request("TENANT"))).getStatusCode().value()); verifyNoInteractions(service); }
    @Test void staffCannotPublish() { assertEquals(403, assertThrows(ResponseStatusException.class, () -> controller.publish(id, null, request("STAFF"))).getStatusCode().value()); verifyNoInteractions(service); }
    @Test void ownerCanPublish() { var body = new PricingContract.Update(from, List.of()); controller.publish(id, body, request("OWNER")); verify(service).publish(id, actor, body); }
    @Test void anonymousUnauthorized() { assertEquals(401, assertThrows(ResponseStatusException.class, () -> controller.read(id, from, to, new MockHttpServletRequest())).getStatusCode().value()); verifyNoInteractions(service); }
}
