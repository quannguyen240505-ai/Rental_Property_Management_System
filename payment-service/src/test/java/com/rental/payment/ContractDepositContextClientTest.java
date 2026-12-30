package com.rental.payment;

import java.util.UUID;
import com.rental.payment.integration.ContractDepositContextClient;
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

class ContractDepositContextClientTest {
    ContractDepositContextClient client;
    MockRestServiceServer server;
    UUID contract=UUID.randomUUID(), room=UUID.randomUUID(), tenant=UUID.randomUUID(),
        user=UUID.randomUUID(), property=UUID.randomUUID();
    @BeforeEach void setup() {
        client=new ContractDepositContextClient("http://rental","http://property");
        server=MockRestServiceServer.bindTo((RestTemplate)ReflectionTestUtils.getField(client,"http")).build();
        var req=new MockHttpServletRequest();req.addHeader("Authorization","Bearer original-caller");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
    }
    @AfterEach void cleanup() { RequestContextHolder.resetRequestAttributes(); server.verify(); }
    @Test void derivesIdentityFromRentalAndPropertyInsteadOfCallerSuppliedIds() {
        server.expect(requestTo("http://rental/api/contracts/"+contract)).andExpect(header("Authorization","Bearer original-caller"))
            .andExpect(headerDoesNotExist("X-Service-Key")).andRespond(withSuccess(contractJson(),MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://rental/api/tenant-profiles/"+tenant)).andExpect(header("Authorization","Bearer original-caller"))
            .andRespond(withSuccess("{\"id\":\""+tenant+"\",\"userId\":\""+user+"\"}",MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://property/api/rooms/"+room)).andExpect(header("Authorization","Bearer original-caller"))
            .andRespond(withSuccess("{\"id\":\""+room+"\",\"propertyId\":\""+property+"\"}",MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://property/api/rooms/"+room+"/contract-eligibility"))
            .andExpect(header("Authorization","Bearer original-caller"))
            .andRespond(withSuccess("{\"roomId\":\""+room+"\",\"propertyId\":\""+property+"\",\"eligible\":true,\"roomStatus\":\"AVAILABLE\"}",MediaType.APPLICATION_JSON));
        var c=client.load(contract,true); assertEquals(user,c.customerId()); assertEquals(property,c.propertyId()); assertNull(c.holdId());
    }
    @ParameterizedTest @ValueSource(ints={401,403,404,409,500})
    void failsClosedOnDependencyErrors(int code) {
        server.expect(anything()).andRespond(withStatus(HttpStatus.valueOf(code)));
        assertEquals(code==500?503:code,assertThrows(ResponseStatusException.class,()->client.load(contract,true)).getStatusCode().value());
    }
    @Test void refusesActiveContractBeforeCollecting() {
        server.expect(anything()).andRespond(withSuccess(contractJson().replace("DRAFT","ACTIVE"),MediaType.APPLICATION_JSON));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->client.load(contract,true)).getStatusCode().value());
    }
    @Test void refusesMismatchedContractResponse() {
        server.expect(anything()).andRespond(withSuccess(contractJson().replace(contract.toString(),UUID.randomUUID().toString()),MediaType.APPLICATION_JSON));
        assertEquals(503,assertThrows(ResponseStatusException.class,()->client.load(contract,true)).getStatusCode().value());
    }
    @Test void requiresBearerToken() {
        RequestContextHolder.resetRequestAttributes();
        assertEquals(401,assertThrows(ResponseStatusException.class,()->client.load(contract,true)).getStatusCode().value());
    }
    String contractJson() {
        return "{\"id\":\""+contract+"\",\"roomId\":\""+room+"\",\"tenantProfileId\":\""+tenant+"\",\"depositRequired\":2000000,\"status\":\"DRAFT\"}";
    }
}
