package com.rental.rental.property;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import com.rental.rental.integration.RentalWorkloadHttpClient;
import com.rental.rental.integration.RentalWorkloadTokenClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.net.URI;
import java.util.function.Function;
@Component
@ConditionalOnProperty(
        prefix = "app.workload",
        name = "enabled",
        havingValue = "true")
public class WorkloadTokenClient {
    private static final String CLIENT =
            "rental-property-lookup";
    private static final String AUDIENCE =
            "property-service";
    private static final String SCOPE =
            "property.rooms.read";
    private static final String OCCUPANCY_HISTORY_SCOPE = "property.occupancy-history.read";
    private final RentalWorkloadTokenClient tokens;
    private final String clientId;
    private final String secret;
    public WorkloadTokenClient(
            RentalWorkloadHttpClient http,
            @Value("${app.workload.token-uri}")
                    String tokenUrl,
            @Value("${app.workload.client-id}")
                    String clientId,
            @Value("${app.workload.client-secret}")
                    String secret) {
        if (!CLIENT.equals(clientId)
                || secret == null
                || secret.isBlank()) {
            throw new IllegalStateException(
                    "Property lookup workload credentials are required");
        }
        URI endpoint;
        try {
            endpoint = URI.create(tokenUrl);
        } catch (RuntimeException ex) {
            throw new IllegalStateException(
                    "Invalid workload token endpoint");
        }
        if (!"/oauth2/token".equals(endpoint.getPath())
                || endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getQuery() != null
                || endpoint.getFragment() != null) {
            throw new IllegalStateException(
                    "Invalid workload token endpoint");
        }
        URI base = RentalWorkloadHttpClient.checkedBaseUrl(
                endpoint.getScheme()
                        + "://"
                        + endpoint.getRawAuthority());
        this.tokens = new RentalWorkloadTokenClient(
                http, base.toString());
        this.clientId = clientId;
        this.secret = secret;
    }
    public String getAccessToken() {
        try {
            return tokens.token(
                    clientId,
                    secret,
                    AUDIENCE,
                    SCOPE);
        } catch (FinanceEvidenceUnavailableException ex) {
            throw unavailable();
        }
    }
    public <T> T withAccessToken(
            Function<String, T> action) {
        return tokens.withToken(
                clientId,
                secret,
                AUDIENCE,
                SCOPE,
                action);
    }
    public <T> T withOccupancyHistoryToken(Function<String, T> action) {
        return tokens.withToken(clientId, secret, AUDIENCE, OCCUPANCY_HISTORY_SCOPE, action);
    }
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "Workload token service unavailable");
    }
}
