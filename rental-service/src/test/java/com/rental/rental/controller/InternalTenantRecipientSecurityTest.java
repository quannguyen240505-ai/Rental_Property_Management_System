package com.rental.rental.controller;

import com.rental.rental.config.InternalWorkloadSecurityConfig;
import com.rental.rental.config.SecurityConfig;
import com.rental.rental.security.AuthIntrospectionClient;
import com.rental.rental.security.BearerTokenFilter;
import com.rental.rental.service.InternalTenantRecipientService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(InternalTenantRecipientController.class)
@Import({SecurityConfig.class, InternalWorkloadSecurityConfig.class, BearerTokenFilter.class})
class InternalTenantRecipientSecurityTest {
    @Autowired MockMvc mvc;
    @MockitoBean InternalTenantRecipientService service;
    @MockitoBean AuthIntrospectionClient authClient;

    private String path() {
        return "/internal/properties/" + UUID.randomUUID() + "/tenant-user-ids?asOf=2026-12-15";
    }

    @Test
    void disabledEndpointDoesNotReturnRecipientsWithoutToken() throws Exception {
        mvc.perform(get(path())).andExpect(status().is4xxClientError());
        verifyNoInteractions(service);
    }

    @Test
    void disabledEndpointRejectsUserJwt() throws Exception {
        mvc.perform(get(path()).header("Authorization", "Bearer user-jwt"))
                .andExpect(status().is4xxClientError());
        verifyNoInteractions(service);
        verifyNoInteractions(authClient);
    }
}
