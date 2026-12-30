
package com.rental.rental.controller;

import com.rental.rental.config.SecurityConfig;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.security.AuthIntrospectionClient;
import com.rental.rental.security.BearerTokenFilter;
import com.rental.rental.service.BillingPeriodCreationService;
import com.rental.rental.service.BillingPeriodQueryService;
import com.rental.rental.dto.BillingPeriodResponse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.UUID;
import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

@WebMvcTest(BillingPeriodController.class)
@Import({SecurityConfig.class, BearerTokenFilter.class})
class BillingPeriodControllerSecurityTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    AuthIntrospectionClient authClient;

    @MockitoBean
    BillingPeriodCreationService service;

    @MockitoBean
    BillingPeriodQueryService queryService;

    private final UUID contractId = UUID.randomUUID();

    private String url() {
        return "/api/contracts/" + contractId
                + "/billing-periods";
    }

    private void mockRole(String token, String role) {
        when(authClient.introspect(token))
                .thenReturn(new AuthIntrospectionClient.AuthUser(
                        true,
                        UUID.randomUUID().toString(),
                        "test-user",
                        role,
                        null
                ));
    }

    @Test
    void withoutToken_returns401() throws Exception {
        mvc.perform(post(url())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"periodNumber\":2}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(service);
    }

    @Test
    void staff_returns403() throws Exception {
        mockRole("staff-token", "STAFF");

        mvc.perform(post(url())
                        .header("Authorization", "Bearer staff-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"periodNumber\":2}"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(service);
    }

    @Test
    void tenant_returns403() throws Exception {
        mockRole("tenant-token", "TENANT");

        mvc.perform(post(url())
                        .header("Authorization", "Bearer tenant-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"periodNumber\":2}"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(service);
    }

    @Test
    void owner_createsBillingPeriod_returns201() throws Exception {
        mockRole("owner-token", "OWNER");

        BillingPeriodSnapshot snapshot =
                new BillingPeriodSnapshot();

        snapshot.setPeriodNumber(2);
        snapshot.setPeriodStart(
                LocalDate.of(2026, 2, 28));
        snapshot.setPeriodEndExclusive(
                LocalDate.of(2026, 3, 31));
        snapshot.setRentAmount(2_000_000L);
        snapshot.setTermsVersion(1);
        snapshot.setOccupancyCertified(false);

        when(service.createNextPeriod(contractId, 2))
                .thenReturn(snapshot);

        mvc.perform(post(url())
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"periodNumber\":2}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.periodNumber").value(2))
                .andExpect(jsonPath("$.rentAmount").value(2000000))
                .andExpect(jsonPath("$.termsVersion").value(1))
                .andExpect(jsonPath("$.occupancyCertified")
                        .value(false));

        verify(service).createNextPeriod(contractId, 2);
    }

    @Test
    void owner_missingPeriodNumber_returns400()
            throws Exception {
        mockRole("owner-token", "OWNER");

        mvc.perform(post(url())
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(service);
    }

    @Test
    void owner_invalidPeriodNumber_returns400()
            throws Exception {
        mockRole("owner-token", "OWNER");

        mvc.perform(post(url())
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"periodNumber\":1}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(service);
    }

    @Test
    void list_withoutToken_returns401() throws Exception {
        mvc.perform(get(url()))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(queryService);
    }

    @Test
    void list_tenant_returns403() throws Exception {
        mockRole("tenant-token", "TENANT");

        mvc.perform(get(url())
                        .header("Authorization", "Bearer tenant-token"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(queryService);
    }

    @Test
    void list_owner_returns200() throws Exception {
        mockRole("owner-token", "OWNER");

        when(queryService.list(contractId))
                .thenReturn(List.of());

        mvc.perform(get(url())
                        .header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(queryService).list(contractId);
    }

    @Test
    void list_staff_returns200() throws Exception {
        mockRole("staff-token", "STAFF");

        when(queryService.list(contractId))
                .thenReturn(List.of());

        mvc.perform(get(url())
                        .header("Authorization", "Bearer staff-token"))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(queryService).list(contractId);
    }

}
