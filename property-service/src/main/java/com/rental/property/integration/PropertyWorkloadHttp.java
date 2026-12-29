package com.rental.property.integration;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Bounded internal HTTP transport. Never follow redirects or expose upstream bodies in errors. */
public final class PropertyWorkloadHttp {
    public static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();

    public static URI baseUri(String value) {
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            boolean local = "http".equalsIgnoreCase(uri.getScheme()) &&
                    ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "[::1]".equals(host));
            if (host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || !(local || "https".equalsIgnoreCase(uri.getScheme()))
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
                throw new IllegalArgumentException();
            }
            return uri;
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid workload service base URL");
        }
    }

    public record Reply(int status, String body) {
        @Override public String toString() { return "Reply[status=" + status + "]"; }
    }

    public Reply send(HttpRequest request, int maxBytes) {
        var future = http.sendAsync(request, ignored -> new LimitedBody(maxBytes));
        try {
            var response = future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            return new Reply(response.statusCode(), new String(response.body(), StandardCharsets.UTF_8));
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new Failure("INTERRUPTED");
        } catch (TimeoutException | ExecutionException ex) {
            future.cancel(true);
            throw new Failure("HTTP_UNAVAILABLE");
        }
    }

    public static final class Failure extends RuntimeException {
        public Failure(String code) { super(code); }
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final int limit;
        private Flow.Subscription subscription;
        LimitedBody(int limit) { this.limit = limit; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            value.request(1);
        }
        @Override public void onNext(List<ByteBuffer> chunks) {
            for (var chunk : chunks) {
                if (chunk.remaining() > limit - bytes.size()) {
                    subscription.cancel();
                    result.completeExceptionally(new Failure("RESPONSE_TOO_LARGE"));
                    return;
                }
                byte[] part = new byte[chunk.remaining()];
                chunk.get(part);
                bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
}
