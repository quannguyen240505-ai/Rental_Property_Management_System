package com.rental.rental.controller;

import com.rental.rental.config.SecurityConfig;
import com.rental.rental.dto.CreateRentalContractRequest;
import com.rental.rental.dto.RentalContractResponse;
import com.rental.rental.entity.RentalContract;
import com.rental.rental.security.AuthIntrospectionClient;
import com.rental.rental.security.BearerTokenFilter;
import com.rental.rental.service.ContractActivationService;
import com.rental.rental.service.CheckoutSettlementService;
import com.rental.rental.service.ContractDepositService;
import com.rental.rental.service.DraftContractManagementService;
import com.rental.rental.service.RentalContractService;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(RentalContractController.class)
@Import({SecurityConfig.class, BearerTokenFilter.class})
class RentalContractControllerSecurityTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private AuthIntrospectionClient authClient;

    @MockitoBean
    private RentalContractService contractService;

    @MockitoBean
    private DraftContractManagementService draftManagementService;

    @MockitoBean
    private ContractDepositService depositService;

    @MockitoBean
    private ContractActivationService activationService;

    @MockitoBean
    private CheckoutSettlementService checkoutService;

    private final UUID contractId = UUID.randomUUID();

    private void mockRole(String token, String role) {
        when(authClient.introspect(token))
                .thenReturn(new AuthIntrospectionClient.AuthUser(
                        true, UUID.randomUUID().toString(),
                        "test-user", role, null
                ));
    }

    @Test
    void missingToken_returns401() throws Exception {
        mvc.perform(get("/api/contracts"))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(contractService);
    }

    @Test
    void owner_getAll_returns200() throws Exception {
        mockRole("owner-token", "OWNER");

        when(contractService.getAll()).thenReturn(List.of());

        mvc.perform(get("/api/contracts")
                        .header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));
    }


    @Test
    void staff_getAll_returns200() throws Exception {
        mockRole("staff-token", "STAFF");

        when(contractService.getAll()).thenReturn(List.of());

        mvc.perform(get("/api/contracts")
                        .header("Authorization", "Bearer staff-token"))
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));

        verify(contractService).getAll();
    }


    @Test
    void invalidToken_returns401() throws Exception {
        when(authClient.introspect("invalid"))
                .thenReturn(new AuthIntrospectionClient.AuthUser(
                        false, null, null, null, null
                ));

        mvc.perform(get("/api/contracts")
                        .header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void authUnavailable_returns503() throws Exception {
        when(authClient.introspect("token"))
                .thenThrow(
                        new AuthIntrospectionClient
                                .AuthServiceUnavailableException()
                );

        mvc.perform(get("/api/contracts")
                        .header("Authorization", "Bearer token"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void owner_negativeRent_returns400() throws Exception {
        mockRole("owner-token", "OWNER");

        String json = """
                {
                  "roomId": "00000000-0000-0000-0000-000000000001",
                  "tenantProfileId": "00000000-0000-0000-0000-000000000002",
                  "startDate": "2026-12-01",
                  "endDate": "2027-12-01",
                  "rentAmount": -1000,
                  "depositRequired": 2000000
                }
                """;

        mvc.perform(post("/api/contracts")
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isBadRequest());

        verify(contractService, never()).createDraft(any());
    }

    @ParameterizedTest
    @CsvSource({"2026-11-01, 2027-05-01", "2026-11-23, 2027-05-17"})
    void contractDatesUseIsoForCreateAndReload(String startDate, String endDate) throws Exception {
        mockRole("owner-token", "OWNER");
        UUID room = UUID.randomUUID();
        UUID tenant = UUID.randomUUID();
        UUID requestId = UUID.randomUUID();
        var request = new CreateRentalContractRequest(
                room, tenant, LocalDate.parse(startDate), LocalDate.parse(endDate),
                3500000L, 7000000L, null, requestId);
        var response = new RentalContractResponse(
                contractId, room, tenant, "DRAFT", request.startDate(), request.endDate(),
                3500000L, 7000000L, null, null, "UNSPECIFIED", 0L, null, requestId);
        when(contractService.createDraft(request)).thenReturn(response);
        when(contractService.getById(contractId)).thenReturn(response);

        String json = """
                {
                  "roomId": "%s",
                  "tenantProfileId": "%s",
                  "startDate": "%s",
                  "endDate": "%s",
                  "rentAmount": 3500000,
                  "depositRequired": 7000000,
                  "creationRequestId": "%s"
                }
                """.formatted(room, tenant, startDate, endDate, requestId);
        mvc.perform(post("/api/contracts")
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.startDate").value(startDate))
                .andExpect(jsonPath("$.endDate").value(endDate))
                .andExpect(jsonPath("$.creationRequestId").value(requestId.toString()));

        mvc.perform(get("/api/contracts/{id}", contractId).header("Authorization", "Bearer owner-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.startDate").value(startDate))
                .andExpect(jsonPath("$.endDate").value(endDate));

        mvc.perform(post("/api/contracts")
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.replace(startDate, "01/11/2026")))
                .andExpect(status().isBadRequest());
        verify(contractService).createDraft(request);
    }

    @Test
    void activate_withoutToken_returns401() throws Exception {

        mvc.perform(
                        post("/api/contracts/{id}/activate", contractId)
                )
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(activationService);
    }

    @Test
    void activate_staff_returns403() throws Exception {

        mockRole("test-token", "STAFF");

        mvc.perform(
                        post("/api/contracts/{id}/activate", contractId)
                                .header("Authorization", "Bearer test-token")
                )
                .andExpect(status().isForbidden());

        verifyNoInteractions(activationService);
    }

    @Test
    void activate_owner_returns200() throws Exception {

        mockRole("test-token", "OWNER");

        RentalContract contract = mock(RentalContract.class);
        when(contract.getId()).thenReturn(contractId);

        RentalContractResponse response =
                new RentalContractResponse(
                        contractId,
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "ACTIVE",
                        java.time.LocalDate.of(2026, 12, 1),
                        java.time.LocalDate.of(2027, 1, 1),
                        5_000_000L,
                        1_000_000L
                );

        when(activationService.activate(contractId))
                .thenReturn(contract);

        when(contractService.getById(contractId))
                .thenReturn(response);

        mvc.perform(
                        post("/api/contracts/{id}/activate", contractId)
                                .header("Authorization", "Bearer test-token")
                                .contentType(MediaType.APPLICATION_JSON)
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACTIVE"));

        verify(activationService).activate(contractId);
    }
    @Test
    void settlement_staff_returns403() throws Exception {
        mockRole("staff-token", "STAFF");

        mvc.perform(
                        get("/api/contracts/{id}/settlement", contractId)
                                .header("Authorization", "Bearer staff-token")
                )
                .andExpect(status().isForbidden());

        verifyNoInteractions(checkoutService);
    }

    @Test
    void settlement_withoutToken_returns401() throws Exception {
        mvc.perform(
                        get("/api/contracts/{id}/settlement", contractId)
                )
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(checkoutService);
    }

    @Test
    void staff_getContractDetail_returns200() throws Exception {
        mockRole("staff-token", "STAFF");

        RentalContractResponse response =
                new RentalContractResponse(
                        contractId,
                        UUID.randomUUID(),
                        UUID.randomUUID(),
                        "DRAFT",
                        java.time.LocalDate.of(2026, 12, 1),
                        java.time.LocalDate.of(2027, 12, 1),
                        3_000_000L,
                        2_000_000L
                );

        when(contractService.getById(contractId))
                .thenReturn(response);

        mvc.perform(get("/api/contracts/{id}", contractId)
                        .header("Authorization", "Bearer staff-token"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id")
                        .value(contractId.toString()))
                .andExpect(jsonPath("$.status")
                        .value("DRAFT"));

        verify(contractService).getById(contractId);
    }


    @Test
    void staff_createContract_returns403() throws Exception {
        mockRole("staff-token", "STAFF");

        mvc.perform(
                        post("/api/contracts")
                                .header("Authorization", "Bearer staff-token")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                        {
                          "roomId": "00000000-0000-0000-0000-000000000001",
                          "tenantProfileId": "00000000-0000-0000-0000-000000000002",
                          "startDate": "2026-12-01",
                          "endDate": "2027-12-01",
                          "rentAmount": 3000000,
                          "depositRequired": 2000000
                        }
                        """)
                )
                .andExpect(status().isForbidden());

        verifyNoInteractions(contractService);
    }

    @Test
    void owner_editDraft_returns200() throws Exception {
        mockRole("owner-token", "OWNER");
        var response = new RentalContractResponse(
                contractId, UUID.randomUUID(), UUID.randomUUID(), "DRAFT",
                LocalDate.of(2026, 11, 1), LocalDate.of(2027, 5, 1),
                3_500_000L, 3_500_000L, null, null, "UNSPECIFIED", 0L, null,
                UUID.randomUUID(), 1L
        );
        when(draftManagementService.editDraft(eq(contractId), any())).thenReturn(response);

        mvc.perform(patch("/api/contracts/{id}", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                        {
                          "expectedVersion": 0,
                          "startDate": "2026-11-01",
                          "endDate": "2027-05-01",
                          "rentAmount": 3500000,
                          "depositRequired": 3500000
                        }
                        """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRAFT"))
                .andExpect(jsonPath("$.version").value(1));
    }

    @Test
    void staff_editDraft_returns403() throws Exception {
        mockRole("staff-token", "STAFF");

        mvc.perform(patch("/api/contracts/{id}", contractId)
                        .header("Authorization", "Bearer staff-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                        {
                          "expectedVersion": 0,
                          "startDate": "2026-11-01",
                          "endDate": "2027-05-01",
                          "rentAmount": 3500000,
                          "depositRequired": 3500000
                        }
                        """))
                .andExpect(status().isForbidden());

        verifyNoInteractions(draftManagementService);
    }

    @Test
    void missingToken_editDraft_returns401() throws Exception {
        mvc.perform(patch("/api/contracts/{id}", contractId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                        {
                          "expectedVersion": 0,
                          "startDate": "2026-11-01",
                          "endDate": "2027-05-01",
                          "rentAmount": 3500000,
                          "depositRequired": 3500000
                        }
                        """))
                .andExpect(status().isUnauthorized());

        verifyNoInteractions(draftManagementService);
    }

    @Test
    void owner_cancelDraft_returns200() throws Exception {
        mockRole("owner-token", "OWNER");
        var response = new RentalContractResponse(
                contractId, UUID.randomUUID(), UUID.randomUUID(), "CANCELLED",
                LocalDate.of(2026, 11, 1), LocalDate.of(2027, 5, 1),
                3_500_000L, 3_500_000L, null, null, "UNSPECIFIED", 0L, null,
                UUID.randomUUID(), 1L
        );
        when(draftManagementService.cancelDraft(eq(contractId), any())).thenReturn(response);

        mvc.perform(post("/api/contracts/{id}/cancel", contractId)
                        .header("Authorization", "Bearer owner-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.version").value(1));
    }

    @Test
    void staff_cancelDraft_returns403() throws Exception {
        mockRole("staff-token", "STAFF");

        mvc.perform(post("/api/contracts/{id}/cancel", contractId)
                        .header("Authorization", "Bearer staff-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedVersion\": 0}"))
                .andExpect(status().isForbidden());

        verifyNoInteractions(draftManagementService);
    }
}
