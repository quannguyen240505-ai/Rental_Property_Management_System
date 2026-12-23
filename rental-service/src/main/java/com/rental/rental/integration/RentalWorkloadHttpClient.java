package com.rental.rental.integration;
import com.rental.rental.exception.FinanceEvidenceUnavailableException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.function.Function;
@Component
public class RentalWorkloadHttpClient {
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final JsonMapper json;
    public RentalWorkloadHttpClient(JsonMapper json) {
        this.json = json;
    }
    public static URI checkedBaseUrl(String value) {
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            boolean loopback =
                    "localhost".equalsIgnoreCase(host)
                    || "127.0.0.1".equals(host)
                    || "[::1]".equals(host);
            boolean allowed =
                    "https".equalsIgnoreCase(uri.getScheme())
                    || (loopback
                        && "http".equalsIgnoreCase(uri.getScheme()));
            if (allowed
                    && host != null
                    && uri.getUserInfo() == null
                    && uri.getQuery() == null
                    && uri.getFragment() == null
                    && (uri.getPath().isEmpty()
                        || "/".equals(uri.getPath()))) {
                return URI.create(
                        uri.getScheme()
                        + "://"
                        + uri.getRawAuthority());
            }
        } catch (RuntimeException ex) {
            // Do not disclose configuration values.
        }
        throw new IllegalStateException(
                "Invalid workload service base URL");
    }
    public <T> T exchange(
            HttpRequest request,
            Class<T> responseType) {
        return exchange(request, content -> json.readValue(content, responseType));
    }

    private <T> T exchange(HttpRequest request, Function<byte[], T> decode) {
        CompletableFuture<HttpResponse<byte[]>> pending = null;
        try {
            pending = client.sendAsync(
                    request,
                    info -> new BoundedBodySubscriber());
            var response = pending.get(
                    5,
                    TimeUnit.SECONDS);
            if (response.statusCode() == 401) {
                throw new UnauthorizedUpstreamException();
            }
            if (response.statusCode() == 404) {
                throw new NotFoundUpstreamException();
            }
            if (response.statusCode() == 409) {
                throw new ConflictUpstreamException();
            }
            if (response.statusCode() != 200) {
                throw new FinanceEvidenceUnavailableException(
                        "Upstream workload request failed: HTTP "
                        + response.statusCode());
            }
            byte[] content = response.body();
            if (content == null || content.length == 0) {
                throw new InvalidUpstreamResponseException(
                        "Empty upstream response");
            }
            T result = decode.apply(content);
            if (result == null) {
                throw new InvalidUpstreamResponseException(
                        "Empty upstream response");
            }
            return result;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new FinanceEvidenceUnavailableException(
                    "Workload request interrupted");
        } catch (FinanceEvidenceUnavailableException ex) {
            throw ex;
        } catch (JacksonException ex) {
            throw new InvalidUpstreamResponseException("Malformed upstream response");
        } catch (Exception ex) {
            throw new FinanceEvidenceUnavailableException(
                    "Workload service unavailable");
        } finally {
            if (pending != null && !pending.isDone()) {
                pending.cancel(true);
            }
        }
    }
    public static final class UnauthorizedUpstreamException
            extends FinanceEvidenceUnavailableException {
        public UnauthorizedUpstreamException() {
            super("Upstream workload authentication rejected");
        }
    }
    public static final class NotFoundUpstreamException
            extends FinanceEvidenceUnavailableException {
        public NotFoundUpstreamException() {
            super("Upstream resource not found");
        }
    }
    public static final class ConflictUpstreamException
            extends FinanceEvidenceUnavailableException {
        public ConflictUpstreamException() {
            super("Upstream workload request failed: HTTP 409");
        }
    }
    public static final class InvalidUpstreamResponseException
            extends FinanceEvidenceUnavailableException {
        public InvalidUpstreamResponseException(String message) {
            super(message);
        }
    }
    private static final class BoundedBodySubscriber
            implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate =
                HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long received;
        private boolean terminated;
        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }
        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }
        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (terminated) {
                return;
            }
            for (ByteBuffer buffer : buffers) {
                received += buffer.remaining();
                if (received > MAX_RESPONSE_BYTES) {
                    terminated = true;
                    subscription.cancel();
                    delegate.onError(
                            new IllegalStateException(
                                    "Upstream response too large"));
                    return;
                }
            }
            delegate.onNext(buffers);
        }
        @Override
        public void onError(Throwable error) {
            if (!terminated) {
                terminated = true;
                delegate.onError(error);
            }
        }
        @Override
        public void onComplete() {
            if (!terminated) {
                terminated = true;
                delegate.onComplete();
            }
        }
    }
    public <T> T get(
            URI uri,
            String token,
            Class<T> responseType) {
        return exchange(getRequest(uri, token), responseType);
    }
    public JsonNode getStrictJson(URI uri, String token) {
        return exchange(getRequest(uri, token), content -> json.readerFor(JsonNode.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                        DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .readValue(content));
    }
    private static HttpRequest getRequest(URI uri, String token) {
        return HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
    }
    public <T> T post(
            URI uri,
            String token,
            Object payload,
            Class<T> responseType) {
        String body;
        try {
            body = json.writeValueAsString(payload);
        } catch (Exception ex) {
            throw new IllegalArgumentException(
                    "Cannot serialize workload request");
        }
        var request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(5))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return exchange(request, responseType);
    }
}
