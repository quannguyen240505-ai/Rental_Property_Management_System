
package com.rental.rental.controller;

import com.rental.rental.config.SecurityConfig;
import com.rental.rental.entity.BillingPeriodSnapshot;
import com.rental.rental.security.AuthIntrospectionClient;
import com.rental.rental.security.BearerTokenFilter;
import com.rental.rental.service.OccupancyCertificationService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(OccupancyCertificationController.class)
@Import({SecurityConfig.class, BearerTokenFilter.class})
class OccupancyCertificationControllerSecurityTest {

    @Autowired
    MockMvc mvc;

    @MockitoBean
    AuthIntrospectionClient authClient;

    @MockitoBean
    OccupancyCertificationService service;

    private final UUID contractId = UUID.randomUUID();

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

    private String url() {
        return "/api/contracts/" + contractId
                + "/billing-context/1/certify";
    }

    @Test
    void withoutToken_returns401() throws Exception {
        mvc.perform(post(url())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmed\":true}"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(service);
    }

    @Test
    void staff_returns403() throws Exception {
        mockRole("staff-token", "STAFF");

        mvc.perform(post(url())
                        .header(
                                "Authorization",
                                "Bearer staff-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmed\":true}"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(service);
    }


    @Test
    void owner_confirmed_returns200() throws Exception {
        mockRole("owner-token", "OWNER");

        BillingPeriodSnapshot snapshot =
                new BillingPeriodSnapshot();

        snapshot.setPeriodNumber(1);
        snapshot.setPeriodStart(
                LocalDate.of(2026, 12, 1));
        snapshot.setPeriodEndExclusive(
                LocalDate.of(2027, 1, 1));
        snapshot.setOccupancyCertified(true);

        when(service.certify(
                contractId,
                1,
                true,
                "Verified records"
        )).thenReturn(snapshot);

        mvc.perform(post(url())
                        .header(
                                "Authorization",
                                "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {
                              "confirmed": true,
                              "certificationNote": "Verified records"
                            }
                            """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.periodNumber").value(1))
                .andExpect(jsonPath("$.occupancyCertified")
                        .value(true));

        verify(service).certify(
                contractId,
                1,
                true,
                "Verified records");
    }


    @Test
    void owner_notConfirmed_returns400() throws Exception {
        mockRole("owner-token", "OWNER");

        mvc.perform(post(url())
                        .header(
                                "Authorization",
                                "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmed\":false}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(service);
    }
}
