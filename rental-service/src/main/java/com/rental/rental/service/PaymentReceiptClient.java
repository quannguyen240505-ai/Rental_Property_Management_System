package com.rental.rental.service;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import org.springframework.web.context.request.*;
import org.springframework.web.server.ResponseStatusException;

/** Forward the authenticated user's token. Never accept amounts from the caller. */
@Component
public class PaymentReceiptClient {
    private final RestTemplate http;
    private final String baseUrl;
    public PaymentReceiptClient(@Value("${app.payment.base-url:http://localhost:8089}") String baseUrl) {
        this.baseUrl = baseUrl;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000); factory.setReadTimeout(5000);
        this.http = new RestTemplate(factory);
    }
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Receipt(UUID receiptId, UUID holdId, UUID roomId, UUID customerId,
                          Long amount, String status, Boolean verified, Boolean eligible) {}
    public Receipt verify(UUID id) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Verified HTTP request required");
        String token = attrs.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
        if (token == null || !token.startsWith("Bearer ") || token.substring(7).isBlank())
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bearer token required");
        var headers = new HttpHeaders(); headers.set(HttpHeaders.AUTHORIZATION, token);
        try {
            var receipt = http.exchange(baseUrl + "/api/deposit-receipts/" + id + "/rental-eligibility",
                    HttpMethod.GET, new HttpEntity<>(headers), Receipt.class).getBody();
            if (receipt == null || !id.equals(receipt.receiptId()) || receipt.holdId() == null
                    || receipt.roomId() == null || receipt.customerId() == null || receipt.amount() == null
                    || receipt.amount() <= 0 || receipt.verified() == null || receipt.eligible() == null)
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid Payment response");
            return receipt;
        } catch (HttpClientErrorException ex) {
            int code = ex.getStatusCode().value();
            if (code == 401 || code == 403 || code == 404 || code == 409)
                throw new ResponseStatusException(HttpStatus.valueOf(code), "Payment rejected receipt", ex);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Payment unavailable", ex);
        } catch (RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Payment unavailable", ex);
        }
    }
}
