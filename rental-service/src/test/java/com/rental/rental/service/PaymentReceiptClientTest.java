package com.rental.rental.service;
import java.util.UUID;
import org.junit.jupiter.api.*;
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
class PaymentReceiptClientTest {
    PaymentReceiptClient client;
    MockRestServiceServer server;
    UUID id=UUID.randomUUID();
    @BeforeEach void setup(){
        client=new PaymentReceiptClient("http://payment");
        server=MockRestServiceServer.bindTo((RestTemplate)ReflectionTestUtils.getField(client,"http")).build();
        var request=new MockHttpServletRequest();request.addHeader("Authorization","Bearer verified-user-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }
    @AfterEach void cleanup(){RequestContextHolder.resetRequestAttributes();server.verify();}
    @Test void forwardsUserTokenAndDecodesActualPaymentResponse(){
        server.expect(requestTo("http://payment/api/deposit-receipts/"+id+"/rental-eligibility"))
            .andExpect(header("Authorization","Bearer verified-user-token"))
            .andRespond(withSuccess("""
            {"receiptId":"%s","receiptReference":"DC-demo","propertyId":"%s","holdId":"%s",
             "roomId":"%s","customerId":"%s","amount":1000000,"status":"OWNER_VERIFIED",
             "verified":true,"eligible":true,"reason":null}
            """.formatted(id,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID()),MediaType.APPLICATION_JSON));
        var receipt=client.verify(id);assertEquals(1000000L,receipt.amount());assertTrue(receipt.verified());
    }
    @Test void failsClosedWhenPaymentUnavailable(){
        server.expect(anything()).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertEquals(503,assertThrows(ResponseStatusException.class,()->client.verify(id)).getStatusCode().value());
    }
    @Test void rejectsMismatchedReceipt(){
        server.expect(anything()).andRespond(withSuccess("{\"receiptId\":\""+UUID.randomUUID()+"\"}",MediaType.APPLICATION_JSON));
        assertEquals(503,assertThrows(ResponseStatusException.class,()->client.verify(id)).getStatusCode().value());
    }
    @Test void requiresBearerRequest(){
        RequestContextHolder.resetRequestAttributes();
        assertEquals(401,assertThrows(ResponseStatusException.class,()->client.verify(id)).getStatusCode().value());
    }
    @Test void refusesTopupBoundToAnotherContract() {
        UUID contract=UUID.randomUUID();
        server.expect(requestTo("http://payment/api/payments/contracts/"+contract+"/deposit-topups/"+id+"/rental-eligibility"))
            .andExpect(header("Authorization","Bearer verified-user-token"))
            .andRespond(withSuccess("{\"receiptId\":\""+id+"\",\"contractId\":\""+UUID.randomUUID()+"\"}",MediaType.APPLICATION_JSON));
        assertEquals(503,assertThrows(ResponseStatusException.class,()->client.verifyTopup(contract,id)).getStatusCode().value());
    }
    @Test void acceptsContractBoundTopupWithoutAHold() {
        UUID contract=UUID.randomUUID();
        server.expect(anything()).andRespond(withSuccess("""
            {"receiptId":"%s","contractId":"%s","roomId":"%s","customerId":"%s",
             "amount":1000000,"status":"OWNER_VERIFIED","verified":true,"eligible":true}
            """.formatted(id,contract,UUID.randomUUID(),UUID.randomUUID()),MediaType.APPLICATION_JSON));
        assertNull(client.verifyTopup(contract,id).holdId());
    }
    @Test void failsClosedWith503WhenTopupListBodyIsNull() {
        UUID contract=UUID.randomUUID();
        server.expect(requestTo("http://payment/api/payments/contracts/"+contract+"/deposit-topups"))
            .andRespond(withSuccess("null",MediaType.APPLICATION_JSON));
        assertEquals(503,assertThrows(ResponseStatusException.class,()->client.listTopupReceipts(contract)).getStatusCode().value());
    }
    @Test void failsClosedWith503WhenTopupListContainsNullElement() {
        UUID contract=UUID.randomUUID();
        server.expect(requestTo("http://payment/api/payments/contracts/"+contract+"/deposit-topups"))
            .andRespond(withSuccess("[null]",MediaType.APPLICATION_JSON));
        assertEquals(503,assertThrows(ResponseStatusException.class,()->client.listTopupReceipts(contract)).getStatusCode().value());
    }
    @Test void failsClosedWith503WhenTopupListElementMissingId() {
        UUID contract=UUID.randomUUID();
        server.expect(requestTo("http://payment/api/payments/contracts/"+contract+"/deposit-topups"))
            .andRespond(withSuccess("[{\"receiptCode\":\"TOPUP-1\"}]",MediaType.APPLICATION_JSON));
        assertEquals(503,assertThrows(ResponseStatusException.class,()->client.listTopupReceipts(contract)).getStatusCode().value());
    }
    @Test void acceptsExplicitEmptyTopupList() {
        UUID contract=UUID.randomUUID();
        server.expect(requestTo("http://payment/api/payments/contracts/"+contract+"/deposit-topups"))
            .andRespond(withSuccess("[]",MediaType.APPLICATION_JSON));
        assertTrue(client.listTopupReceipts(contract).isEmpty());
    }
}
