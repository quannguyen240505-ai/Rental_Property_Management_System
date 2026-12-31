package com.rental.property.controller;

import com.rental.property.auth.PropertyAccessService;
import com.rental.property.service.ViewingService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ViewingManagementControllerTest {
    private final ViewingService service = mock(ViewingService.class);
    private final PropertyAccessService access = mock(PropertyAccessService.class);
    private final ViewingController controller = new ViewingController(service, access, mock(com.rental.property.integration.AuthCustomerNames.class));
    private final UUID actor = UUID.randomUUID();

    private MockHttpServletRequest request(String role) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("authenticatedRole", role);
        request.setAttribute("authenticatedUserId", actor);
        when(access.verifiedUserId(request)).thenReturn(actor);
        return request;
    }

    @Test
    void ownerReadsAll() {
        var r = request("OWNER");
        when(access.isOwner(r)).thenReturn(true);
        when(service.managed(true, List.of())).thenReturn(List.of());
        assertEquals(200, controller.managed(r).getStatusCode().value());
        verify(service).managed(true, List.of());
        verify(access, never()).getVisiblePropertyIds(r);
    }

    @Test
    void staffReadsOnlyAssignedProperties() {
        var r = request("STAFF");
        List<UUID> scope = List.of(UUID.randomUUID());
        when(access.isOwner(r)).thenReturn(false);
        when(access.getVisiblePropertyIds(r)).thenReturn(scope);
        when(service.managed(false, scope)).thenReturn(List.of());
        assertEquals(200, controller.managed(r).getStatusCode().value());
        verify(service).managed(false, scope);
    }

    @Test
    void customerCannotReadManagementHistory() {
        var r = request("CUSTOMER");
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> controller.managed(r)).getStatusCode().value());
        verifyNoInteractions(service);
    }

    @Test
    void tenantCannotReadManagementHistory() {
        var r = request("TENANT");
        assertEquals(403, assertThrows(ResponseStatusException.class,
                () -> controller.managed(r)).getStatusCode().value());
        verifyNoInteractions(service);
    }
}