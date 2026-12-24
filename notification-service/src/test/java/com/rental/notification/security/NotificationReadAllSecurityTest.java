package com.rental.notification.security;

import com.rental.notification.controller.NotificationController;
import com.rental.notification.service.NotificationService;
import jakarta.servlet.Filter;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitConfig(NotificationReadAllSecurityTest.Config.class)
@WebAppConfiguration
class NotificationReadAllSecurityTest {
    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @Import({NotificationSecurityConfig.class, NotificationController.class})
    static class Config {
        @Bean AuthIntrospectionClient auth() { return mock(AuthIntrospectionClient.class); }
        @Bean NotificationAuthFilter filter(AuthIntrospectionClient auth) { return new NotificationAuthFilter(auth); }
        @Bean NotificationService service() { return mock(NotificationService.class); }
    }
    @Autowired WebApplicationContext context;
    @Autowired AuthIntrospectionClient auth;
    @Autowired NotificationService service;
    MockMvc mvc;
    @BeforeEach void setup() {
        reset(auth, service);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
    }
    @Test void allAuthenticatedRolesCanReadOwnInbox() throws Exception {
        for (String role : List.of("OWNER", "STAFF", "TENANT", "CUSTOMER")) {
            UUID user = UUID.randomUUID();
            when(auth.verify(role)).thenReturn(new AuthIntrospectionClient.Identity(user, role));
            when(service.markAllRead(user)).thenReturn(List.of());
            mvc.perform(patch("/api/notifications/me/read-all").header("Authorization", "Bearer " + role))
                    .andExpect(status().isOk());
            verify(service).markAllRead(user);
        }
        verifyNoMoreInteractions(service);
    }
    @Test void anonymousAndInvalidTokenAreDenied() throws Exception {
        mvc.perform(patch("/api/notifications/me/read-all")).andExpect(status().isUnauthorized());
        mvc.perform(patch("/api/notifications/me/read-all").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }
    @Test void otherPatchRoutesRemainDenied() throws Exception {
        when(auth.verify("valid")).thenReturn(new AuthIntrospectionClient.Identity(UUID.randomUUID(), "OWNER"));
        mvc.perform(patch("/api/notifications/me/arbitrary").header("Authorization", "Bearer valid"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }
}
