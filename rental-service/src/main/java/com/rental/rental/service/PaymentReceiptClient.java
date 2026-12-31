package com.rental.rental.service;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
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
        var transport = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.http = new RestTemplate(factory);
    }
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Receipt(UUID receiptId, UUID holdId, UUID roomId, UUID customerId,
                          Long amount, String status, Boolean verified, Boolean eligible) {}
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Topup(UUID receiptId, UUID contractId, UUID holdId, UUID roomId, UUID customerId,
                        Long amount, String status, Boolean verified, Boolean eligible) {}
    public Receipt verifyTopup(UUID contractId, UUID id) {
        Topup r = request("/api/payments/contracts/" + contractId + "/deposit-topups/" + id + "/rental-eligibility", Topup.class);
        if (r == null || !id.equals(r.receiptId()) || !contractId.equals(r.contractId())
                || r.roomId() == null || r.customerId() == null || r.amount() == null || r.amount() <= 0
                || r.verified() == null || r.eligible() == null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid Payment top-up response");
        return new Receipt(r.receiptId(),r.holdId(),r.roomId(),r.customerId(),r.amount(),r.status(),r.verified(),r.eligible());
    }
    public Receipt verify(UUID id) {
        Receipt r = request("/api/deposit-receipts/" + id + "/rental-eligibility", Receipt.class);
        if (r == null || !id.equals(r.receiptId()) || r.holdId() == null || r.roomId() == null
                || r.customerId() == null || r.amount() == null || r.amount() <= 0
                || r.verified() == null || r.eligible() == null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid Payment response");
        return r;
    }
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record ReceiptMetadata(UUID id, String receiptCode, UUID contractId, UUID holdId,
                                  UUID roomId, UUID customerId) {}

    public List<ReceiptMetadata> listHoldReceipts(UUID holdId) {
        return list("/api/deposit-receipts?holdId=" + holdId);
    }

    public List<ReceiptMetadata> listTopupReceipts(UUID contractId) {
        return list("/api/payments/contracts/" + contractId + "/deposit-topups");
    }

    private List<ReceiptMetadata> list(String path) {
        ReceiptMetadata[] rows = request(path, ReceiptMetadata[].class);
        if (rows == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid Payment receipt list response");
        }
        for (ReceiptMetadata row : rows) {
            if (row == null || row.id() == null) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Invalid Payment receipt list response");
            }
        }
        return List.of(rows);
    }

    private <T> T request(String path, Class<T> type) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Verified HTTP request required");
        String token = attrs.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
        if (token == null || !token.startsWith("Bearer ") || token.substring(7).isBlank())
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Bearer token required");
        var headers = new HttpHeaders(); headers.set(HttpHeaders.AUTHORIZATION, token);
        try {
            return http.exchange(baseUrl + path, HttpMethod.GET, new HttpEntity<>(headers), type).getBody();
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
