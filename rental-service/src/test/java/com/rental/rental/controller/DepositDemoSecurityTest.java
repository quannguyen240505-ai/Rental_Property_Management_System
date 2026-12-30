package com.rental.rental.controller;
import com.rental.rental.config.SecurityConfig;
import com.rental.rental.dto.DepositSummaryResponse;
import com.rental.rental.security.*;
import com.rental.rental.service.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
@WebMvcTest({ContractDepositController.class,TenantProfileController.class})
@Import({SecurityConfig.class,BearerTokenFilter.class})
class DepositDemoSecurityTest {
    @Autowired MockMvc mvc;
    @MockitoBean AuthIntrospectionClient auth;
    @MockitoBean ApplyContractDepositService deposits;
    @MockitoBean AppliedContractDepositQuery applied;
    @MockitoBean TenantProfileService tenants;
    UUID id=UUID.randomUUID(),receipt=UUID.randomUUID();
    void role(String role){when(auth.introspect("token")).thenReturn(new AuthIntrospectionClient.AuthUser(true,UUID.randomUUID().toString(),"test",role,null));}
    @Test void ownerCanApplyVerifiedReceipt() throws Exception {
        role("OWNER");when(deposits.apply(id,receipt)).thenReturn(new DepositSummaryResponse(id,100L,100L,0L));
        mvc.perform(post("/api/contracts/"+id+"/deposits").header("Authorization","Bearer token").contentType(MediaType.APPLICATION_JSON).content("{\"receiptId\":\""+receipt+"\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.depositRemaining").value(0));
        verify(deposits).apply(id,receipt);
    }
    @ParameterizedTest @ValueSource(strings={"STAFF","CUSTOMER","TENANT"})
    void otherRolesCannotApplyOrReadTenantDirectory(String role) throws Exception {
        role(role);
        mvc.perform(post("/api/contracts/"+id+"/deposits").header("Authorization","Bearer token").contentType(MediaType.APPLICATION_JSON).content("{\"receiptId\":\""+receipt+"\"}"))
            .andExpect(status().isForbidden());
        mvc.perform(get("/api/tenant-profiles").header("Authorization","Bearer token")).andExpect(status().isForbidden());
        verifyNoInteractions(deposits,tenants);
    }
    @ParameterizedTest @ValueSource(strings={"STAFF","CUSTOMER","TENANT"})
    void nonOwnersCannotReadAppliedReceipts(String role) throws Exception {
        role(role);
        mvc.perform(get("/api/contracts/" + id + "/deposits").header("Authorization", "Bearer token"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(applied);
    }

    @Test void ownerCanLoadTenantDirectory() throws Exception {
        role("OWNER");when(tenants.list()).thenReturn(List.of());
        mvc.perform(get("/api/tenant-profiles").header("Authorization","Bearer token")).andExpect(status().isOk()).andExpect(content().json("[]"));
    }
    @Test void missingTokenCannotApply() throws Exception {
        mvc.perform(post("/api/contracts/"+id+"/deposits").contentType(MediaType.APPLICATION_JSON).content("{\"receiptId\":\""+receipt+"\"}"))
            .andExpect(status().isUnauthorized());verifyNoInteractions(deposits);
    }
    @Test void missingReceiptRejected() throws Exception {
        role("OWNER");mvc.perform(post("/api/contracts/"+id+"/deposits").header("Authorization","Bearer token").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isBadRequest());verifyNoInteractions(deposits);
    }
    @Test void ownerCanApplyContractBoundTopup() throws Exception {
        role("OWNER");when(deposits.applyTopup(id,receipt)).thenReturn(new DepositSummaryResponse(id,200L,200L,0L));
        mvc.perform(post("/api/contracts/"+id+"/deposits/topups").header("Authorization","Bearer token")
            .contentType(MediaType.APPLICATION_JSON).content("{\"receiptId\":\""+receipt+"\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.depositRemaining").value(0));
        verify(deposits).applyTopup(id,receipt);
    }
    @ParameterizedTest @ValueSource(strings={"STAFF","CUSTOMER","TENANT"})
    void nonOwnersCannotApplyTopups(String r) throws Exception {
        role(r);mvc.perform(post("/api/contracts/"+id+"/deposits/topups").header("Authorization","Bearer token")
            .contentType(MediaType.APPLICATION_JSON).content("{\"receiptId\":\""+receipt+"\"}"))
            .andExpect(status().isForbidden());verifyNoInteractions(deposits);
    }
}
