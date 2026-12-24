package com.rental.rental.integration;
import com.rental.rental.dto.PropertyPricingResponse;
import com.rental.rental.dto.PropertyPricingResponse.Policy;
import com.rental.rental.service.PropertyPricingValidator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
@Component
public class RentalPropertyPricingClient {
    private static final String CLIENT =
            "rental-property-pricing";
    private static final String AUDIENCE =
            "property-service";
    private static final String SCOPE =
            "property.pricing.read";
    private final RentalWorkloadHttpClient http;
    private final RentalWorkloadTokenClient tokens;
    private final boolean enabled;
    private final String baseUrl;
    private final String secret;
    public RentalPropertyPricingClient(
            RentalWorkloadHttpClient http,
            RentalWorkloadTokenClient tokens,
            @Value("${rental.outbound.pricing-enabled:false}")
                    boolean enabled,
            @Value("${rental.outbound.pricing-base-url:}")
                    String baseUrl,
            @Value("${rental.outbound.pricing-client-secret:}")
                    String secret
    ) {
        this.http = http;
        this.tokens = tokens;
        this.enabled = enabled;
        this.baseUrl = baseUrl;
        this.secret = secret;
    }
    public Policy read(
            UUID propertyId,
            LocalDate startDate,
            List<String> applicableFees
    ) {
        if (!enabled || baseUrl.isBlank()
                || secret.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "PROPERTY_PRICING_NOT_CONFIGURED");
        }
        if (propertyId == null || startDate == null) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_PRICING_CONTEXT");
        }
        PropertyPricingResponse response;
        try {
            URI endpoint = RentalWorkloadHttpClient
                    .checkedBaseUrl(baseUrl)
                    .resolve("/internal/properties/"
                            + propertyId
                            + "/pricing?from=" + startDate
                            + "&to=" + startDate.plusDays(1));
            String token = tokens.token(
                    CLIENT, secret, AUDIENCE, SCOPE);
            HttpRequest request = HttpRequest
                    .newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(5))
                    .header("Accept", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            response = http.exchange(
                    request,
                    PropertyPricingResponse.class);
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "PROPERTY_PRICING_UNAVAILABLE");
        }
        return PropertyPricingValidator.select(
                response,
                propertyId,
                startDate,
                applicableFees
        );
    }
}
