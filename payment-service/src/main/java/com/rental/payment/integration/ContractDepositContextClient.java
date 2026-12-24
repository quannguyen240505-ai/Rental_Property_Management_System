package com.rental.payment.integration;

import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.context.request.*;
import org.springframework.web.server.ResponseStatusException;

/** Reads authoritative Rental identities and checks current Property access using the caller's JWT. */
@Component
public class ContractDepositContextClient {
    private final RestTemplate http;
    private final String rentalUrl;
    private final String propertyUrl;

    public ContractDepositContextClient(
            @Value("${rental.base-url:http://localhost:8083}") String rentalUrl,
            @Value("${property.base-url:http://localhost:8082}") String propertyUrl) {
        this.rentalUrl = rentalUrl;
        this.propertyUrl = propertyUrl;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(5000);
        http = new RestTemplate(factory);
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Contract(UUID id, UUID roomId, UUID tenantProfileId, UUID holdId,
                           Long depositRequired, String status) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Tenant(UUID id, UUID userId) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Room(UUID id, UUID propertyId) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Eligibility(UUID roomId, UUID propertyId, Boolean eligible,
                              UUID holdId, UUID customerId, String roomStatus) {}
    public record Context(UUID contractId, UUID propertyId, UUID roomId, UUID customerId,
                          UUID holdId, long depositRequired, String status) {}

    public Context load(UUID contractId, boolean requireDraft) {
        Contract contract = get(rentalUrl + "/api/contracts/" + contractId, Contract.class);
        if (contract == null || !contractId.equals(contract.id()) || contract.roomId() == null
                || contract.tenantProfileId() == null || contract.depositRequired() == null
                || contract.depositRequired() < 0 || contract.status() == null) throw invalid();
        if (requireDraft && !"DRAFT".equals(contract.status()))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "DRAFT_CONTRACT_REQUIRED");
        Tenant tenant = get(rentalUrl + "/api/tenant-profiles/" + contract.tenantProfileId(), Tenant.class);
        Room room = get(propertyUrl + "/api/rooms/" + contract.roomId(), Room.class);
        if (tenant == null || !contract.tenantProfileId().equals(tenant.id()) || tenant.userId() == null
                || room == null || !contract.roomId().equals(room.id()) || room.propertyId() == null) throw invalid();
        if (requireDraft) {
            Eligibility e = get(propertyUrl + "/api/rooms/" + contract.roomId() + "/contract-eligibility", Eligibility.class);
            if (e == null || !room.id().equals(e.roomId()) || !room.propertyId().equals(e.propertyId())
                    || e.eligible() == null || e.roomStatus() == null) throw invalid();
            boolean matchingRoom = contract.holdId() == null
                    ? "AVAILABLE".equals(e.roomStatus()) && e.holdId() == null
                    : "RESERVED".equals(e.roomStatus()) && contract.holdId().equals(e.holdId())
                        && tenant.userId().equals(e.customerId());
            if (!Boolean.TRUE.equals(e.eligible()) || !matchingRoom)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "ROOM_NOT_ELIGIBLE");
        }
        return new Context(contract.id(), room.propertyId(), room.id(), tenant.userId(),
                contract.holdId(), contract.depositRequired(), contract.status());
    }

    private <T> T get(String url, Class<T> type) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "HTTP_REQUEST_REQUIRED");
        String bearer = attrs.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
        if (bearer == null || !bearer.startsWith("Bearer ") || bearer.substring(7).isBlank())
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "BEARER_REQUIRED");
        var headers = new HttpHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, bearer);
        try {
            return http.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), type).getBody();
        } catch (HttpClientErrorException ex) {
            int code = ex.getStatusCode().value();
            if (code == 401 || code == 403 || code == 404 || code == 409)
                throw new ResponseStatusException(HttpStatus.valueOf(code), "CONTRACT_CONTEXT_REJECTED", ex);
            throw invalid();
        } catch (RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "CONTRACT_CONTEXT_UNAVAILABLE", ex);
        }
    }

    private ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "INVALID_CONTRACT_CONTEXT");
    }
}
