package com.rental.rental.property;
import com.rental.rental.integration.RentalWorkloadHttpClient;
import com.rental.rental.integration.RentalWorkloadTokenClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.util.UUID;
@Component
@ConditionalOnProperty(
        name = "rental.outbound.property-enabled",
        havingValue = "true")
public class HttpPropertyLifecycleClient
        implements PropertyLifecycleClient {
    private final RentalWorkloadHttpClient http;
    private final RentalWorkloadTokenClient tokens;
    private final URI baseUrl;
    private final String secret;
    public HttpPropertyLifecycleClient(
            RentalWorkloadHttpClient http,
            RentalWorkloadTokenClient tokens,
            @Value("${rental.outbound.property-base-url:}")
                    String baseUrl,
            @Value("${rental.outbound.property-client-secret:}")
                    String secret) {
        this.http = http;
        this.tokens = tokens;
        this.baseUrl =
                RentalWorkloadHttpClient.checkedBaseUrl(baseUrl);
        if (secret.isBlank()) {
            throw new IllegalStateException(
                    "Property workload secret is required");
        }
        this.secret = secret;
    }
    @Override
    public PropertyLifecycleAck occupy(
            UUID roomId,
            PropertyOccupyRequest request) {
        return dispatch(
                roomId,
                "occupy",
                request);
    }
    @Override
    public PropertyLifecycleAck release(
            UUID roomId,
            PropertyReleaseRequest request) {
        return dispatch(
                roomId,
                "release",
                request);
    }
    private PropertyLifecycleAck dispatch(
            UUID roomId,
            String operation,
            Object request) {
        if (roomId == null || request == null) {
            throw new IllegalArgumentException(
                    "Property lifecycle identities are required");
        }
        return tokens.withToken(
                "rental-property-lifecycle",
                secret,
                "property-service",
                "property.rooms.write",
                token -> http.post(
                        baseUrl.resolve(
                                "/internal/rooms/"
                                + roomId
                                + "/"
                                + operation),
                        token,
                        request,
                        PropertyLifecycleAck.class)
        );
    }
}
