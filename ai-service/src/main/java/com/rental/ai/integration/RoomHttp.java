package com.rental.ai.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.stereotype.Component;

@Component
class RoomHttp {
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();

    static URI baseUrl(String value) {
        return baseUrl(value, false);
    }

    static URI workerBaseUrl(String value) {
        return baseUrl(value, true);
    }

    private static URI baseUrl(String value, boolean allowInternalHttp) {
        try {
            URI uri = URI.create(value);
            String host = uri.getHost();
            boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
            if (host != null && ("https".equalsIgnoreCase(uri.getScheme()) || (local || allowInternalHttp) && "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Never echo a configured URL with credentials.
        }
        if (allowInternalHttp) throw new IllegalArgumentException("Invalid room embedding worker URL");
        throw new IllegalStateException("Room service URL must be HTTPS or loopback HTTP");
    }

    HttpResponse<byte[]> exchange(HttpRequest request, int limit, Duration timeout) {
        var pending = client.sendAsync(request, info -> new BoundedBody(limit));
        try {
            return pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new TransportFailure();
        } catch (TimeoutException | ExecutionException ex) {
            throw new TransportFailure();
        } finally {
            if (!pending.isDone()) pending.cancel(true);
        }
    }

    static final class TransportFailure extends RuntimeException {
        TransportFailure() { super("Room service request failed"); }
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int remaining;
        private boolean stopped;

        private BoundedBody(int limit) { remaining = limit; }

        @Override
        public java.util.concurrent.CompletionStage<byte[]> getBody() { return delegate.getBody(); }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (stopped) return;
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > remaining) {
                    subscription.cancel();
                    onError(new TransportFailure());
                    return;
                }
                remaining -= buffer.remaining();
            }
            delegate.onNext(buffers);
        }

        @Override
        public void onError(Throwable error) {
            if (!stopped) {
                stopped = true;
                delegate.onError(error);
            }
        }

        @Override
        public void onComplete() {
            if (!stopped) {
                stopped = true;
                delegate.onComplete();
            }
        }
    }
}
