package com.rental.property.auth;

import com.rental.property.controller.InternalPropertyRoomLookupController;
import com.rental.property.service.PropertyRoomLookupService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(InternalPropertyRoomLookupController.class)
@Import({PropertyWorkloadSecurityConfig.class, PropertyApiSecurityConfig.class, PropertyApiSecurityInterceptor.class})
@TestPropertySource(properties = "WORKLOAD_PROPERTY_INTERNAL_ENABLED=false")
class PropertyRoomLookupDisabledSecurityTest {
    @Autowired MockMvc mvc;
    @MockitoBean PropertyRoomLookupService lookup;
    @MockitoBean AuthIntrospectionClient introspection;

    @Test void closedGateRejectsEvenBearerAndLegacyKey() throws Exception {
        String path = "/internal/properties/" + UUID.randomUUID() + "/room-ids";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).header("Authorization", "Bearer test-only")).andExpect(status().isUnauthorized());
        mvc.perform(get(path).header("X-Service-Key", "test-only")).andExpect(status().isUnauthorized());
        verifyNoInteractions(lookup, introspection);
    }
}
