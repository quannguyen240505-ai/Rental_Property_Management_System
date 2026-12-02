package com.rental.billing;

import java.time.LocalDate;
import java.util.*;
import com.rental.billing.dto.InvoiceRequest;
import com.rental.billing.service.InvoiceContractVerifier;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.*;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class InvoiceContractVerifierTest {
    UUID contract=UUID.randomUUID(),room=UUID.randomUUID(),property=UUID.randomUUID(),tenant=UUID.randomUUID(),user=UUID.randomUUID();
    InvoiceContractVerifier client;MockRestServiceServer server;
    @BeforeEach void setup(){
        client=new InvoiceContractVerifier("http://rental","http://property");
        server=MockRestServiceServer.bindTo((RestTemplate)ReflectionTestUtils.getField(client,"http")).build();
        var request=new MockHttpServletRequest();request.addHeader("Authorization","Bearer caller-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
    @AfterEach void close(){RequestContextHolder.resetRequestAttributes();server.verify();}
    InvoiceRequest request(UUID roomId,UUID propertyId,UUID tenantUserId,String period){
        return new InvoiceRequest(propertyId,roomId,contract,tenantUserId,period,LocalDate.of(2026,12,31),List.of());
    }
    String contractJson(String status){return """
        {"id":"%s","roomId":"%s","tenantProfileId":"%s","status":"%s","startDate":"2026-12-01","endDate":"2027-11-30"}
        """.formatted(contract,room,tenant,status);}
    void expectContract(String status){server.expect(requestTo("http://rental/api/contracts/"+contract))
        .andExpect(header("Authorization","Bearer caller-token")).andExpect(headerDoesNotExist("X-Service-Key"))
        .andRespond(withSuccess(contractJson(status),MediaType.APPLICATION_JSON));}
    void expectIdentities(){
        server.expect(requestTo("http://rental/api/tenant-profiles/"+tenant)).andExpect(header("Authorization","Bearer caller-token"))
            .andRespond(withSuccess("{\"id\":\""+tenant+"\",\"userId\":\""+user+"\"}",MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://property/api/rooms/"+room)).andExpect(header("Authorization","Bearer caller-token"))
            .andRespond(withSuccess("{\"id\":\""+room+"\",\"propertyId\":\""+property+"\"}",MediaType.APPLICATION_JSON));
    }
    @Test void verifiesActualActiveContractAndTenantUserId(){expectContract("ACTIVE");expectIdentities();
        assertDoesNotThrow(()->client.verify(request(room,property,user,"2026-12")));}
    @ParameterizedTest @ValueSource(strings={"DRAFT","ENDED","CANCELLED"})
    void refusesNonActiveContract(String status){expectContract(status);
        assertEquals("ACTIVE_CONTRACT_REQUIRED",assertThrows(ResponseStatusException.class,()->client.verify(request(room,property,user,"2026-12"))).getReason());}
    @ParameterizedTest @ValueSource(strings={"tenantProfileId","property","outsidePeriod"})
    void rejectsWrongIdentityOrPeriod(String field){expectContract("ACTIVE");expectIdentities();
        var r=request(room,field.equals("property")?UUID.randomUUID():property,field.equals("tenantProfileId")?tenant:user,
            field.equals("outsidePeriod")?"2026-11":"2026-12");
        assertEquals(409,assertThrows(ResponseStatusException.class,()->client.verify(r)).getStatusCode().value());}
    @Test void refusesWrongRoomBeforeReadingOtherIdentities(){expectContract("ACTIVE");
        assertEquals("INVOICE_CONTRACT_MISMATCH",assertThrows(ResponseStatusException.class,
            ()->client.verify(request(UUID.randomUUID(),property,user,"2026-12"))).getReason());}
    @ParameterizedTest @ValueSource(ints={401,403,404,503})
    void neverBypassesUpstreamFailures(int code){server.expect(anything()).andRespond(withStatus(HttpStatus.valueOf(code)));
        assertEquals(code,assertThrows(ResponseStatusException.class,()->client.verify(request(room,property,user,"2026-12"))).getStatusCode().value());}
}
