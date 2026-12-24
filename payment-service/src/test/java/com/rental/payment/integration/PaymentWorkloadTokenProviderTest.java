package com.rental.payment.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.rental.payment.integration.PaymentWorkloadTokenProvider.Client;
import com.rental.payment.integration.PaymentWorkloadTokenProvider.InvalidClient;
import com.rental.payment.integration.PaymentWorkloadTokenProvider.InvalidScope;
import com.rental.payment.integration.PaymentWorkloadTokenProvider.MissingCredential;
import com.rental.payment.integration.PaymentWorkloadTokenProvider.RejectedRequest;
import com.rental.payment.integration.PaymentWorkloadTokenProvider.TemporarilyUnavailable;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PaymentWorkloadTokenProviderTest {
    private static final Instant START = Instant.parse("2026-12-10T00:00:00Z");
    private static final String SECRET = "sëcret +:/?";
    private static final String TOKEN_URL_PATH = "/oauth2/token";
    private HttpServer auth;
    private AtomicInteger calls;
    private AtomicInteger status;
    private AtomicLong ttl;
    private AtomicReference<String> error;
    private AtomicReference<String> lastAuthorization;
    private AtomicReference<String> lastBody;
    private AtomicReference<String> lastContentType;
    private AtomicInteger redirectTargetCalls;
    private AtomicReference<CountDownLatch> requestEntered;
    private AtomicReference<CountDownLatch> allowResponse;
    private ExecutorService authExecutor;
    private MutableClock clock;
    private PaymentWorkloadTokenProvider provider;

    @BeforeEach
    void startAuthFixture() throws Exception {
        calls = new AtomicInteger();
        status = new AtomicInteger(200);
        ttl = new AtomicLong(300);
        error = new AtomicReference<>("");
        lastAuthorization = new AtomicReference<>();
        lastBody = new AtomicReference<>();
        lastContentType = new AtomicReference<>();
        redirectTargetCalls = new AtomicInteger();
        requestEntered = new AtomicReference<>();
        allowResponse = new AtomicReference<>();
        auth = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authExecutor = Executors.newCachedThreadPool();
        auth.setExecutor(authExecutor);
        auth.createContext("/should-not-follow", exchange -> {
            redirectTargetCalls.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        auth.createContext(TOKEN_URL_PATH, exchange -> {
            calls.incrementAndGet();
            lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            CountDownLatch entered = requestEntered.get();
            if (entered != null) entered.countDown();
            CountDownLatch gate = allowResponse.get();
            if (gate != null) {
                try {
                    if (!gate.await(3, TimeUnit.SECONDS)) throw new IOException("fixture timed out");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IOException(ex);
                }
            }
            int responseStatus = status.get();
            if (responseStatus == 302) exchange.getResponseHeaders().set("Location", "/should-not-follow");
            String payload = responseStatus == 200 ? tokenResponse("token-" + calls.get(), ttl.get(),
                    requestedScope(lastBody.get())) : "{\"error\":\"" + error.get() + "\"}";
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
            exchange.sendResponseHeaders(responseStatus, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        auth.start();
        clock = new MutableClock(START);
        provider = newProvider(Map.of(Client.CHECKOUT, SECRET,
                Client.RECONCILIATION, "reconciliation-secret", Client.OUTBOX, "outbox-secret"));
    }

    @AfterEach
    void stopAuthFixture() {
        if (auth != null) auth.stop(0);
        if (authExecutor != null) authExecutor.shutdownNow();
    }

    @Test
    void usesUtf8FormEncodedClientSecretBasicAndAllowlistedAudienceAndScope() {
        provider.token(Client.CHECKOUT);
        String encodedCredentials = "payment-checkout:" + URLEncoder.encode(SECRET, StandardCharsets.UTF_8);
        String expectedBasic = "Basic " + Base64.getEncoder().encodeToString(encodedCredentials.getBytes(StandardCharsets.UTF_8));
        assertThat(lastAuthorization.get()).isEqualTo(expectedBasic);
        assertThat(lastContentType.get()).isEqualTo("application/x-www-form-urlencoded; charset=UTF-8");
        assertThat(lastBody.get()).isEqualTo("grant_type=client_credentials&scope="
                + URLEncoder.encode(Client.CHECKOUT.scope(), StandardCharsets.UTF_8)
                + "&audience=billing-service");
    }

    @Test
    void cachesPerIndependentClientAndAudienceScopeIdentity() {
        var checkout = provider.token(Client.CHECKOUT);
        var reconciliation = provider.token(Client.RECONCILIATION);
        var outbox = provider.token(Client.OUTBOX);
        assertThat(checkout.value()).isNotEqualTo(reconciliation.value()).isNotEqualTo(outbox.value());
        assertThat(provider.token(Client.CHECKOUT)).isEqualTo(checkout);
        assertThat(provider.token(Client.RECONCILIATION)).isEqualTo(reconciliation);
        assertThat(provider.token(Client.OUTBOX)).isEqualTo(outbox);
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    void renewsThirtySecondsBeforeExpiryAndDoesNotCacheTtlAtOrBelowThirtySeconds() {
        ttl.set(90);
        var first = provider.token(Client.CHECKOUT);
        clock.advanceSeconds(59);
        assertThat(provider.token(Client.CHECKOUT)).isEqualTo(first);
        clock.advanceSeconds(1);
        assertThat(provider.token(Client.CHECKOUT).value()).isNotEqualTo(first.value());
        assertThat(calls.get()).isEqualTo(2);

        ttl.set(30);
        var shortToken = provider.token(Client.RECONCILIATION);
        var nextToken = provider.token(Client.RECONCILIATION);
        assertThat(nextToken.value()).isNotEqualTo(shortToken.value());
        assertThat(calls.get()).isEqualTo(4);
    }

    @Test
    void concurrentCallersShareOneInFlightRenewal() throws Exception {
        int workers = 12;
        var start = new CountDownLatch(1);
        var ready = new CountDownLatch(workers);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        requestEntered.set(entered);
        allowResponse.set(release);
        try (var executor = Executors.newFixedThreadPool(workers)) {
            var results = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int index = 0; index < workers; index++) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(2, TimeUnit.SECONDS)) throw new AssertionError("start latch timeout");
                    return provider.token(Client.OUTBOX).value();
                }));
            }
            assertThat(ready.await(2, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            for (var result : results) assertThat(result.get(3, TimeUnit.SECONDS)).isEqualTo("token-1");
        } finally {
            release.countDown();
        }
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void invalidationOnlyEvictsTheRejectedTokenAndAllowsRenewal() {
        var rejected = provider.token(Client.CHECKOUT);
        provider.invalidate(Client.CHECKOUT, "unrelated-token");
        assertThat(provider.token(Client.CHECKOUT)).isEqualTo(rejected);
        provider.invalidate(Client.CHECKOUT, rejected.value());
        var renewed = provider.token(Client.CHECKOUT);
        assertThat(renewed.value()).isNotEqualTo(rejected.value());
        provider.invalidate(Client.CHECKOUT, rejected.value());
        assertThat(provider.token(Client.CHECKOUT)).isEqualTo(renewed);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void distinguishesInvalidClientInvalidScopeAndTemporaryAuthFailureWithoutEchoingBody() {
        status.set(401);
        error.set("invalid_client");
        assertThatThrownBy(() -> provider.token(Client.CHECKOUT)).isInstanceOf(InvalidClient.class);
        status.set(400);
        error.set("invalid_scope");
        assertThatThrownBy(() -> provider.token(Client.CHECKOUT)).isInstanceOf(InvalidScope.class);
        status.set(503);
        error.set("temporarily_unavailable-secret-must-not-escape");
        assertThatThrownBy(() -> provider.token(Client.CHECKOUT)).isInstanceOf(TemporarilyUnavailable.class)
                .hasMessageNotContaining("temporarily_unavailable-secret-must-not-escape")
                .hasMessageNotContaining(SECRET);
    }

    @Test
    void rejectsRedirectAndMissingCredentialsWithoutFollowingOrCallingAuth() {
        status.set(302);
        assertThatThrownBy(() -> provider.token(Client.CHECKOUT)).isInstanceOf(RejectedRequest.class);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(redirectTargetCalls.get()).isZero();

        int before = calls.get();
        var noSecret = newProvider(Map.of(Client.CHECKOUT, "", Client.RECONCILIATION, "r", Client.OUTBOX, "o"));
        assertThatThrownBy(() -> noSecret.token(Client.CHECKOUT)).isInstanceOf(MissingCredential.class)
                .hasMessageContaining("WORKLOAD_PAYMENT_CHECKOUT_CLIENT_SECRET");
        var noEndpoint = new PaymentWorkloadTokenProvider("", Map.of(Client.CHECKOUT, SECRET),
                HttpClient.newHttpClient(), clock);
        assertThatThrownBy(() -> noEndpoint.token(Client.CHECKOUT)).isInstanceOf(MissingCredential.class)
                .hasMessageContaining("WORKLOAD_PAYMENT_TOKEN_URL");
        assertThat(calls.get()).isEqualTo(before);
    }

    @Test
    void rejectsInsecureNonLoopbackTokenEndpoint() {
        assertThatThrownBy(() -> new PaymentWorkloadTokenProvider("http://auth.example.test/oauth2/token",
                Map.of(Client.CHECKOUT, SECRET), HttpClient.newHttpClient(), clock))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private PaymentWorkloadTokenProvider newProvider(Map<Client, String> credentials) {
        return new PaymentWorkloadTokenProvider("http://127.0.0.1:" + auth.getAddress().getPort() + TOKEN_URL_PATH,
                credentials, HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(2))
                        .followRedirects(HttpClient.Redirect.NEVER).build(), clock);
    }

    private static String requestedScope(String body) {
        for (String item : body.split("&")) {
            if (item.startsWith("scope=")) return java.net.URLDecoder.decode(item.substring(6), StandardCharsets.UTF_8);
        }
        return "";
    }

    private static String tokenResponse(String token, long expiresIn, String scope) {
        return "{\"access_token\":\"" + token + "\",\"token_type\":\"Bearer\",\"expires_in\":"
                + expiresIn + ",\"scope\":\"" + scope + "\"}";
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> instant;
        MutableClock(Instant value) { instant = new AtomicReference<>(value); }
        void advanceSeconds(long seconds) { instant.updateAndGet(value -> value.plusSeconds(seconds)); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant.get(); }
    }
}
