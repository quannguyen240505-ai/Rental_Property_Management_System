package com.rental.billing.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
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
public class PropertyPricingClient {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Item(String chargeCode, String lineType, String description, String unit, Long unitPrice) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Policy(UUID policyId, int version, LocalDate effectiveFrom, LocalDate effectiveTo, List<Item> items) {}

    private record Response(UUID propertyId, String currency, List<Policy> policies) {}

    private final RestClient property;

    public PropertyPricingClient(@Value("${property.base-url}") String baseUrl) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(Duration.ofSeconds(5));
        property = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
    }

    public Policy atPeriodStart(UUID propertyId, LocalDate start, Authentication authentication) {
        BillingAccess.owner(authentication);
        if (!(authentication instanceof BearerTokenAuthentication bearer)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "USER_BEARER_REQUIRED");
        }

        Response response;
        try {
            response = property.get().uri("/api/properties/{id}/pricing?from={from}&to={to}",
                            propertyId, start, start.plusDays(1))
                    .headers(headers -> headers.setBearerAuth(bearer.getToken().getTokenValue()))
                    .retrieve()
                    .onStatus(status -> status.is3xxRedirection(), (request, redirect) -> {
                        throw invalidPolicy();
                    })
                    .body(Response.class);
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (status == 401 || status == 403 || status == 404 || status == 409) {
                throw new ResponseStatusException(ex.getStatusCode(), "PROPERTY_PRICING_REJECTED");
            }
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PROPERTY_PRICING_UNAVAILABLE");
        } catch (RestClientException ex) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "PROPERTY_PRICING_UNAVAILABLE");
        }

        if (response == null || !propertyId.equals(response.propertyId()) || !"VND".equals(response.currency())
                || response.policies() == null) {
            throw invalidPolicy();
        }
        var covering = response.policies().stream().filter(policy -> covers(policy, start)).toList();
        if (covering.size() != 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "PROPERTY_PRICING_COVERAGE_REQUIRED");
        }
        Policy policy = covering.getFirst();
        if (policy.policyId() == null || policy.version() < 1 || policy.items() == null || policy.items().isEmpty()) {
            throw invalidPolicy();
        }
        var codes = new HashSet<String>();
        for (Item item : policy.items()) {
            if (item == null || item.chargeCode() == null || !codes.add(item.chargeCode())
                    || item.lineType() == null || item.unit() == null || item.unitPrice() == null
                    || item.unitPrice() < 0 || item.description() == null || item.description().isBlank()
                    || item.description().length() > 255) {
                throw invalidPolicy();
            }
        }
        return policy;
    }

    private static boolean covers(Policy policy, LocalDate start) {
        if (policy == null || policy.effectiveFrom() == null
                || (policy.effectiveTo() != null && !policy.effectiveFrom().isBefore(policy.effectiveTo()))) {
            throw invalidPolicy();
        }
        return !start.isBefore(policy.effectiveFrom())
                && (policy.effectiveTo() == null || start.isBefore(policy.effectiveTo()));
    }

    private static ResponseStatusException invalidPolicy() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "PROPERTY_PRICING_INVALID");
    }
}