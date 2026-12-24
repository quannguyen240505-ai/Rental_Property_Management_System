package com.rental.billing;

import com.rental.billing.service.MeterPropertyVerifier;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.*;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.*;
import org.springframework.web.server.ResponseStatusException;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class MeterPropertyVerifierTest {
    private final UUID room = UUID.randomUUID();
    private final UUID property = UUID.randomUUID();
    private final MeterPropertyVerifier verifier = new MeterPropertyVerifier("http://property");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(
            (RestTemplate) ReflectionTestUtils.getField(verifier, "http")).build();

    @BeforeEach void requestContext() {
        var request = new MockHttpServletRequest();
        request.addHeader(HttpHeaders.AUTHORIZATION, "Bearer test-caller");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach void cleanup() {
        RequestContextHolder.resetRequestAttributes();
        server.verify();
    }

    @Test void checksBothIdentitiesWithCallersAuthorization() {
        expectRoom(property);
        expectProperty();
        verifier.verify(room.toString(), property.toString());
    }

    @Test void rejectsUnknownRoom() {
        server.expect(requestTo("http://property/api/rooms/" + room)).andRespond(withStatus(HttpStatus.NOT_FOUND));
        assertStatus(404);
    }

    @Test void rejectsUnknownProperty() {
        expectRoom(property);
        server.expect(requestTo("http://property/api/properties/" + property)).andRespond(withStatus(HttpStatus.NOT_FOUND));
        assertStatus(404);
    }

    @Test void rejectsRoomThatBelongsToDifferentProperty() {
        expectRoom(UUID.randomUUID());
        expectProperty();
        assertStatus(409);
    }

    @ParameterizedTest @ValueSource(ints = {401, 403, 503})
    void failsClosedOnUpstreamRejection(int status) {
        server.expect(requestTo("http://property/api/rooms/" + room))
                .andRespond(withStatus(HttpStatus.valueOf(status)));
        assertStatus(status);
    }

    @Test void readsStaffAssignmentsWithCallersBearer() {
        server.expect(requestTo("http://property/api/properties"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-caller"))
                .andRespond(withSuccess("[{\"id\":\"" + property + "\"}]", MediaType.APPLICATION_JSON));
        assertEquals(java.util.List.of(property.toString()), verifier.assignedProperties());
    }

    @Test void rejectsMalformedStaffAssignmentInsteadOfAuthorizing() {
        server.expect(requestTo("http://property/api/properties"))
                .andRespond(withSuccess("[{}]", MediaType.APPLICATION_JSON));
        assertEquals(503, assertThrows(ResponseStatusException.class, verifier::assignedProperties)
                .getStatusCode().value());
    }


    private void assertStatus(int status) {
        var error = assertThrows(ResponseStatusException.class,
                () -> verifier.verify(room.toString(), property.toString()));
        assertEquals(status, error.getStatusCode().value());
    }

    private void expectRoom(UUID actualProperty) {
        server.expect(requestTo("http://property/api/rooms/" + room))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-caller"))
                .andRespond(withSuccess("""
                        {"id":"%s","propertyId":"%s"}
                        """.formatted(room, actualProperty), MediaType.APPLICATION_JSON));
    }

    private void expectProperty() {
        server.expect(requestTo("http://property/api/properties/" + property))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer test-caller"))
                .andRespond(withSuccess("""
                        {"id":"%s"}
                        """.formatted(property), MediaType.APPLICATION_JSON));
    }
}
