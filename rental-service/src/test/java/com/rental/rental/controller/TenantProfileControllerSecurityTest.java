package com.rental.rental.controller;

import com.rental.rental.config.SecurityConfig;
import com.rental.rental.dto.TenantProfileResponse;
import com.rental.rental.security.AuthIntrospectionClient;
import com.rental.rental.security.BearerTokenFilter;
import com.rental.rental.service.TenantProfileService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(TenantProfileController.class)
@Import({SecurityConfig.class, BearerTokenFilter.class})
class TenantProfileControllerSecurityTest {
    private static final String PATH = "/api/tenant-profiles";
    private final UUID target = UUID.randomUUID();
    private final String request = """
            {"userId":"%s","fullName":"Tenant fixture"}
            """.formatted(target);

    @Autowired MockMvc mvc;
    @MockitoBean AuthIntrospectionClient auth;
    @MockitoBean TenantProfileService service;

    @ParameterizedTest
    @ValueSource(strings = {"STAFF", "CUSTOMER", "TENANT"})
    void deniesOtherRolesBeforeProfileCreation(String role) throws Exception {
        authenticate(role);
        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer actor-fixture")
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void missingAuthenticationCannotCreateProfile() throws Exception {
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @ValueSource(strings = {"expired-fixture", "revoked-fixture"})
    void inactiveTokenCannotCreateProfile(String token) throws Exception {
        when(auth.introspect(token)).thenReturn(
                new AuthIntrospectionClient.AuthUser(false, null, null, null, null));
        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void authOutagePreventsProfileCreation() throws Exception {
        when(auth.introspect("actor-fixture")).thenThrow(new AuthIntrospectionClient.AuthServiceUnavailableException());
        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer actor-fixture")
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @CsvSource({"true,201", "false,200"})
    void returnsProfileForCreationOrReuse(boolean created, int expectedStatus) throws Exception {
        authenticate("OWNER");
        var profile = new TenantProfileResponse(UUID.randomUUID(), target, "Tenant fixture", null, null, null, null);
        when(service.create(any(), eq("Bearer actor-fixture")))
                .thenReturn(new TenantProfileService.CreationResult(profile, created));

        mvc.perform(post(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer actor-fixture")
                        .contentType(MediaType.APPLICATION_JSON).content(request))
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.id").value(profile.id().toString()))
                .andExpect(jsonPath("$.userId").value(target.toString()));
    }

    private void authenticate(String role) {
        when(auth.introspect("actor-fixture"))
                .thenReturn(new AuthIntrospectionClient.AuthUser(true, UUID.randomUUID().toString(), "fixture", role, null));
    }
}
