package com.rental.billing.service;

import com.rental.billing.dto.ContractBillingContext;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.server.ResponseStatusException;

@Component
public class RentalBillingContextClient {
    private final RestClient rental;

    public RentalBillingContextClient(@Value("${rental.base-url:http://localhost:8083}") String baseUrl) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(5));
        rental = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
    }

    public ContractBillingContext fetch(UUID contractId, UUID roomId, UUID propertyId, int periodNumber,
            Authentication authentication) {
        BillingAccess.staffOperator(authentication);
        if (!(authentication instanceof BearerTokenAuthentication bearer)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "USER_BEARER_REQUIRED");
        }
        if (contractId == null || roomId == null || propertyId == null || periodNumber < 1 || periodNumber > 1200) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_BILLING_CONTEXT_REQUEST");
        }

        ContractBillingContext context;
        try {
            context = rental.get().uri("/api/contracts/{id}/billing-context?periodNumber={period}", contractId, periodNumber)
                    .headers(headers -> headers.setBearerAuth(bearer.getToken().getTokenValue()))
                    .retrieve()
                    .onStatus(status -> status.is3xxRedirection(), (request, response) -> {
                        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "RENTAL_BILLING_CONTEXT_INVALID");
                    })
                    .body(ContractBillingContext.class);
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403 || status == 404 || status == 409) {
                throw new ResponseStatusException(ex.getStatusCode(), "RENTAL_BILLING_CONTEXT_REJECTED");
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "RENTAL_BILLING_CONTEXT_UNAVAILABLE");
        } catch (RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "RENTAL_BILLING_CONTEXT_UNAVAILABLE");
        }

        if (context == null || !contractId.equals(context.contractId()) || !roomId.equals(context.roomId())
                || !propertyId.equals(context.propertyId()) || !Integer.valueOf(periodNumber).equals(context.periodNumber())
                || context.tenantUserId() == null
                || !("ACTIVE".equals(context.contractStatus()) || "ENDED".equals(context.contractStatus()))) {
            throw invalidContext();
        }
        try {
            RentCalculator.validate(context);
        } catch (IllegalArgumentException ex) {
            throw invalidContext();
        }
        if (!context.contextFingerprint().equals(RentalContextFingerprint.compute(context))) {
            throw invalidContext();
        }
        return context;
    }

    private static ResponseStatusException invalidContext() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "INVALID_RENTAL_BILLING_CONTEXT");
    }
}
