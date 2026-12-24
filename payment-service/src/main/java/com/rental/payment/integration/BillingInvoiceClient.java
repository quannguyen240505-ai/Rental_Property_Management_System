package com.rental.payment.integration;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.server.ResponseStatusException;

@Component
public class BillingInvoiceClient {
    private final RestTemplate http;
    private final String baseUrl;

    public BillingInvoiceClient(@Value("${billing.base-url:http://localhost:8084}") String baseUrl) {
        this.baseUrl = baseUrl;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(5000);
        http = new RestTemplate(factory);
    }

    public record Invoice(UUID id, UUID tenantUserId, UUID propertyId, String status,
                          Long outstandingAmount) {}

    public Invoice find(UUID invoiceId, BearerTokenAuthentication actor) {
        var headers = new HttpHeaders();
        headers.setBearerAuth(actor.getToken().getTokenValue());
        try {
            return http.exchange(baseUrl + "/api/invoices/{id}", HttpMethod.GET,
                    new HttpEntity<Void>(headers), Invoice.class, invoiceId).getBody();
        } catch (HttpClientErrorException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403 || status == 404) {
                throw new ResponseStatusException(ex.getStatusCode(), "INVOICE_ACCESS_REJECTED");
            }
            throw unavailable();
        } catch (RestClientException ex) {
            throw unavailable();
        }
    }

    private ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "BILLING_UNAVAILABLE");
    }
}
