package com.rental.rental.controller;

import com.rental.rental.config.WorkloadSecurityConfig;
import com.rental.rental.config.SecurityConfig;
import com.rental.rental.security.AuthIntrospectionClient;
import com.rental.rental.security.BearerTokenFilter;
import com.rental.rental.service.InternalTenantRecipientService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.BadJwtException;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(InternalTenantRecipientController.class)
@Import({SecurityConfig.class, WorkloadSecurityConfig.class, BearerTokenFilter.class})
@TestPropertySource(properties = {
        "rental.workload.internal-enabled=true",
        "rental.workload.issuer=http://127.0.0.1:8081",
        "rental.workload.jwks-url=http://127.0.0.1:8081/oauth2/jwks",
        "rental.workload.billing-client-id=billing-settlement-rental",
        "app.workload.enabled=false"
})
class InternalTenantRecipientEnabledSecurityTest {
    @Autowired MockMvc mvc;
    @MockitoBean InternalTenantRecipientService service;
    @MockitoBean AuthIntrospectionClient authClient;
    @MockitoBean JwtDecoder workloadJwtDecoder;

    private final UUID propertyId = UUID.randomUUID();
    private String path() {
        return "/internal/properties/" + propertyId + "/tenant-user-ids?asOf=2026-12-15";
    }

    private Jwt jwt(String scope) {
        Instant iat = Instant.now();
        return Jwt.withTokenValue("test-only")
                .header("alg", "RS256")
                .header("typ", "at+jwt")
                .subject("property-rental-lookup")
                .claim("client_id", "property-rental-lookup")
                .claim("scope", scope)
                .claim("aud", List.of("rental-service"))
                .claim("iss", "http://127.0.0.1:8081")
                .claim("jti", UUID.randomUUID().toString())
                .issuedAt(iat)
                .expiresAt(iat.plusSeconds(300))
                .build();
    }

    @Test
    void missingTokenReturns401() throws Exception {
        mvc.perform(get(path())).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void invalidTokenReturns401() throws Exception {
        when(workloadJwtDecoder.decode("bad"))
                .thenThrow(new BadJwtException("Invalid JWT"));
        mvc.perform(get(path()).header("Authorization", "Bearer bad"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }

    @Test
    void validTokenWithoutRequiredScopeReturns403() throws Exception {
        when(workloadJwtDecoder.decode("wrong-scope"))
                .thenReturn(jwt("property.rooms.read"));
        mvc.perform(get(path()).header("Authorization", "Bearer wrong-scope"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void eventUsesVietnamDateAcrossUtcMidnightAndFailsClosedWithoutVerifiedHistory() throws Exception {
        when(workloadJwtDecoder.decode("good")).thenReturn(jwt("rental.tenants.read"));
        mvc.perform(get(path() + "&occurredAt=2026-12-14T17:00:00Z")
                        .header("Authorization", "Bearer good"))
                .andExpect(status().isConflict());
        verifyNoInteractions(service);
    }

    @Test
    void inconsistentEventDateReturns400() throws Exception {
        when(workloadJwtDecoder.decode("good")).thenReturn(jwt("rental.tenants.read"));
        mvc.perform(get(path() + "&occurredAt=2026-12-14T16:59:59Z")
                        .header("Authorization", "Bearer good"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void validScopedWorkloadMayReadRecipientIds() throws Exception {
        UUID tenant = UUID.randomUUID();
        when(workloadJwtDecoder.decode("good"))
                .thenReturn(jwt("rental.tenants.read"));
        when(service.findTenantUserIds(eq(propertyId), any()))
                .thenReturn(List.of(tenant));
        mvc.perform(get(path()).header("Authorization", "Bearer good"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.propertyId").value(propertyId.toString()))
                .andExpect(jsonPath("$.tenantUserIds[0]").value(tenant.toString()));
        verifyNoInteractions(authClient);
    }
}
