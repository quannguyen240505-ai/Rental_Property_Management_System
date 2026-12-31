
package com.rental.rental.controller;

import com.rental.rental.config.SecurityConfig;
import com.rental.rental.entity.ContractOccupancyInterval;
import com.rental.rental.security.AuthIntrospectionClient;
import com.rental.rental.security.BearerTokenFilter;
import com.rental.rental.service.ContractOccupancyService;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;

@WebMvcTest(ContractOccupancyController.class)
@Import({SecurityConfig.class, BearerTokenFilter.class})
class ContractOccupancyControllerSecurityTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private AuthIntrospectionClient authClient;

    @MockitoBean
    private ContractOccupancyService occupancyService;

    private final UUID contractId = UUID.randomUUID();
    private final UUID occupantId = UUID.randomUUID();
    private final UUID savedIntervalId = UUID.randomUUID();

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

    private String validJson() {
        return """
                {
                    "occupantId": "%s",
                    "primary": true,
                    "occupiedFrom": "2026-12-10",
                    "occupiedToExclusive": null
                }
                """.formatted(occupantId);
    }

    private void mockSuccessfulRecord() {
        ContractOccupancyInterval saved =
                new ContractOccupancyInterval();

        ReflectionTestUtils.setField(saved, "id", savedIntervalId);
        saved.setOccupantId(occupantId);
        saved.setPrimary(true);
        saved.setOccupiedFrom(LocalDate.of(2026, 12, 10));

        when(occupancyService.record(
                eq(contractId),
                eq(occupantId),
                eq(true),
                eq(LocalDate.of(2026, 12, 10)),
                isNull()
        )).thenReturn(saved);
    }

    @Test
    void withoutToken_returns401() throws Exception {
        mvc.perform(post(
                        "/api/contracts/{id}/occupancy",
                        contractId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validJson()))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(occupancyService);
    }

    @Test
    void tenantRole_returns403() throws Exception {
        mockRole("tenant-token", "TENANT");

        mvc.perform(post(
                        "/api/contracts/{id}/occupancy",
                        contractId)
                        .header("Authorization", "Bearer tenant-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validJson()))
                .andExpect(status().isForbidden());

        verifyNoInteractions(occupancyService);
    }

    @Test
    void owner_recordsOccupancy_returns201() throws Exception {
        mockRole("owner-token", "OWNER");
        mockSuccessfulRecord();

        mvc.perform(post(
                        "/api/contracts/{id}/occupancy",
                        contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validJson()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.intervalId").value(savedIntervalId.toString()))
                .andExpect(jsonPath("$.occupantId")
                        .value(occupantId.toString()))
                .andExpect(jsonPath("$.primary").value(true))
                .andExpect(jsonPath("$.occupiedFrom")
                        .value("2026-12-10"));

        verify(occupancyService).record(
                eq(contractId),
                eq(occupantId),
                eq(true),
                eq(LocalDate.of(2026, 12, 10)),
                isNull()
        );
    }

    @Test
    void staff_recordsOccupancy_returns201() throws Exception {
        mockRole("staff-token", "STAFF");
        mockSuccessfulRecord();

        mvc.perform(post(
                        "/api/contracts/{id}/occupancy",
                        contractId)
                        .header("Authorization", "Bearer staff-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validJson()))
                .andExpect(status().isCreated());

        verify(occupancyService).record(
                eq(contractId),
                eq(occupantId),
                eq(true),
                eq(LocalDate.of(2026, 12, 10)),
                isNull()
        );
    }

    @Test
    void missingOccupantId_returns400() throws Exception {
        mockRole("owner-token", "OWNER");

        mvc.perform(post(
                        "/api/contracts/{id}/occupancy",
                        contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                    "primary": true,
                                    "occupiedFrom": "2026-12-10"
                                }
                                """))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(occupancyService);
    }

    @Test
    void staffOutsidePropertyScope_returns403() throws Exception {
        mockRole("staff-token", "STAFF");

        when(occupancyService.record(
                eq(contractId),
                eq(occupantId),
                eq(true),
                eq(LocalDate.of(2026, 12, 10)),
                isNull()
        )).thenThrow(new ResponseStatusException(
                HttpStatus.FORBIDDEN,
                "Outside property scope"
        ));

        mvc.perform(post(
                        "/api/contracts/{id}/occupancy",
                        contractId)
                        .header("Authorization", "Bearer staff-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validJson()))
                .andExpect(status().isForbidden());
    }

    @Test
    void close_withoutToken_returns401() throws Exception {
        UUID intervalId = UUID.randomUUID();

        mvc.perform(patch(
                        "/api/contracts/{contractId}/occupancy/{intervalId}/close",
                        contractId, intervalId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {
                                "occupiedToExclusive": "2027-02-15"
                            }
                            """))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(occupancyService);
    }

    @Test
    void close_tenantRole_returns403() throws Exception {
        mockRole("tenant-token", "TENANT");

        UUID intervalId = UUID.randomUUID();

        mvc.perform(patch(
                        "/api/contracts/{contractId}/occupancy/{intervalId}/close",
                        contractId, intervalId)
                        .header("Authorization", "Bearer tenant-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {
                                "occupiedToExclusive": "2027-02-15"
                            }
                            """))
                .andExpect(status().isForbidden());

        verifyNoInteractions(occupancyService);
    }

    @Test
    void close_owner_returns200() throws Exception {
        mockRole("owner-token", "OWNER");

        UUID intervalId = UUID.randomUUID();
        LocalDate end = LocalDate.of(2027, 2, 15);

        ContractOccupancyInterval saved =
                new ContractOccupancyInterval();

        ReflectionTestUtils.setField(saved, "id", savedIntervalId);
        saved.setOccupantId(occupantId);
        saved.setPrimary(true);
        saved.setOccupiedFrom(LocalDate.of(2026, 12, 10));
        saved.setOccupiedToExclusive(end);

        when(occupancyService.close(
                contractId, intervalId, end))
                .thenReturn(saved);

        mvc.perform(patch(
                        "/api/contracts/{contractId}/occupancy/{intervalId}/close",
                        contractId, intervalId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                            {
                                "occupiedToExclusive": "2027-02-15"
                            }
                            """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intervalId").value(savedIntervalId.toString()))
                .andExpect(jsonPath("$.occupantId")
                        .value(occupantId.toString()))
                .andExpect(jsonPath("$.occupiedToExclusive")
                        .value("2027-02-15"));

        verify(occupancyService)
                .close(contractId, intervalId, end);
    }

    @Test
    void read_ownerGetsSameIntervalResponse() throws Exception {
        mockRole("owner-token", "OWNER");
        ContractOccupancyInterval saved = new ContractOccupancyInterval();
        ReflectionTestUtils.setField(saved, "id", savedIntervalId);
        saved.setOccupantId(occupantId);
        saved.setPrimary(true);
        saved.setOccupiedFrom(LocalDate.of(2026, 12, 10));
        saved.setOccupiedToExclusive(LocalDate.of(2027, 2, 15));
        when(occupancyService.read(contractId, savedIntervalId)).thenReturn(saved);

        mvc.perform(get("/api/contracts/{contractId}/occupancy/{intervalId}", contractId, savedIntervalId)
                        .header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.intervalId").value(savedIntervalId.toString()))
                .andExpect(jsonPath("$.occupantId").value(occupantId.toString()))
                .andExpect(jsonPath("$.primary").value(true))
                .andExpect(jsonPath("$.occupiedFrom").value("2026-12-10"))
                .andExpect(jsonPath("$.occupiedToExclusive").value("2027-02-15"));
    }

    @Test
    void close_missingEndDate_returns400() throws Exception {
        mockRole("owner-token", "OWNER");

        UUID intervalId = UUID.randomUUID();

        mvc.perform(patch(
                        "/api/contracts/{contractId}/occupancy/{intervalId}/close",
                        contractId, intervalId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        verifyNoInteractions(occupancyService);
    }

    @Test
    void list_owner_returns200() throws Exception {
        mockRole("owner-token", "OWNER");

        ContractOccupancyInterval saved = new ContractOccupancyInterval();
        ReflectionTestUtils.setField(saved, "id", savedIntervalId);
        saved.setOccupantId(occupantId);
        saved.setPrimary(true);
        saved.setOccupiedFrom(LocalDate.of(2026, 12, 1));
        saved.setOccupiedToExclusive(null);
        when(occupancyService.list(contractId)).thenReturn(List.of(saved));

        mvc.perform(get("/api/contracts/{contractId}/occupancy", contractId)
                        .header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].intervalId").value(savedIntervalId.toString()))
                .andExpect(jsonPath("$[0].primary").value(true));
    }

    @Test
    void list_withoutToken_returns401() throws Exception {
        mvc.perform(get("/api/contracts/{contractId}/occupancy", contractId))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(occupancyService);
    }

}
