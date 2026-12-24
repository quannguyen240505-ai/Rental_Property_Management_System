package com.rental.payment.integration;

import static com.rental.payment.integration.PaymentProvider.Failure.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

class PayOSPaymentProviderTest {
    private static final String LINK = "124c33293c43417ab7879e14c8d9eb18";
    private static final String OTHER = "124c33293c43417ab7879e14c8d9eb19";
    private static final String KEY = "synthetic-checksum-for-http-tests";
    private static final String RETURN = "https://rental.invalid/return";
    private static final String CANCEL = "https://rental.invalid/cancel";
    private static final JsonMapper JSON = new JsonMapper();
    private final UUID transaction = UUID.randomUUID();
    private final UUID invoice = UUID.randomUUID();
    private final PayOSCheckoutStore store = mock(PayOSCheckoutStore.class);
    private final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();
    private final BlockingQueue<Reply> replies = new LinkedBlockingQueue<>();
    private HttpServer server;
    private PayOSPaymentProvider provider;

    record Request(String method, String path, String body, String client, String key) {}
    record Reply(int code, String body, long delay) {}

    @BeforeEach
    void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        new String(exchange.getRequestBody().readAllBytes(), UTF_8),
                        exchange.getRequestHeaders().getFirst("x-client-id"),
                        exchange.getRequestHeaders().getFirst("x-api-key")));
                var reply = replies.poll(3, TimeUnit.SECONDS);
                if (reply == null) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                Thread.sleep(reply.delay());
                byte[] bytes = reply.body().getBytes(UTF_8);
                exchange.sendResponseHeaders(reply.code(), bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        provider = adapter(Duration.ofSeconds(8));
        useOrder(null);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void postsFullAmountAndSignedNumericOrderAndKeepsCheckoutPending() throws Exception {
        when(store.claimCreate(123)).thenReturn(true);
        when(store.saveCheckout(123, LINK, "https://pay.payos.vn/web/" + LINK, "synthetic-qr")).thenReturn(true);
        reply(Map.of("orderCode", 123, "amount", 3000, "currency", "VND", "status", "PENDING",
                "paymentLinkId", LINK, "checkoutUrl", "https://pay.payos.vn/web/" + LINK, "qrCode", "synthetic-qr"));
        var result = provider.createCheckout(request());
        assertEquals(LINK, result.providerTransactionId());
        assertEquals(URI.create("https://pay.payos.vn/web/" + LINK), result.url());
        var sent = sent("POST", "");
        var body = JSON.readTree(sent.body());
        assertEquals(123, body.get("orderCode").longValue());
        assertEquals(3000, body.get("amount").longValue());
        assertEquals(RETURN, body.get("returnUrl").stringValue());
        assertEquals(CANCEL, body.get("cancelUrl").stringValue());
        assertEquals(digest("amount=3000&cancelUrl=" + CANCEL + "&description=TIEN NHA&orderCode=123&returnUrl="
                + RETURN), body.get("signature").stringValue());
        var calls = inOrder(store);
        calls.verify(store).allocate(transaction);
        calls.verify(store).claimCreate(123);
        calls.verify(store).saveCheckout(123, LINK, result.url().toString(), "synthetic-qr");
        assertFalse(provider.supportsTenantCheckout());
    }

    @Test
    void uncertainPostRetriesWithInquiryAndSwitchesToKnownLink() throws Exception {
        when(store.claimCreate(123)).thenReturn(true, false);
        replies.add(new Reply(200, "{}", 2200));
        assertEquals(TIMEOUT, failure(() -> adapter(Duration.ofSeconds(1)).createCheckout(request())));
        sent("POST", "");
        when(store.bindLink(123, LINK)).thenReturn(true);
        reply(inquiry("PENDING", 0));
        assertEquals(CHECKOUT_DETAILS_UNAVAILABLE, failure(() -> provider.createCheckout(request())));
        sent("GET", "/123");
        useOrder(LINK);
        reply(inquiry("PAID", 3000));
        assertEquals(PaymentProvider.Status.SUCCESS, provider.query(transaction).status());
        sent("GET", "/" + LINK);
        assertTrue(requests.isEmpty());
        verify(store, never()).saveCheckout(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void rejectsProviderErrorsAndInconsistentOrUnknownStates() throws Exception {
        useOrder(LINK);
        for (var entry : Map.of(400, REJECTED, 429, RATE_LIMITED, 500, UPSTREAM, 200, INVALID_RESPONSE).entrySet()) {
            replies.add(new Reply(entry.getKey(), "{broken", 0));
            assertEquals(entry.getValue(), failure(() -> provider.query(transaction)));
            sent("GET", "/" + LINK);
        }
        for (var data : java.util.List.of(inquiry("PAID", 2999), inquiry("UNRECOGNIZED", 0),
                with(inquiry("PAID", 3000), "currency", "USD"),
                with(inquiry("PAID", 3000), "id", OTHER),
                with(inquiry("PAID", 3000), "orderCode", 321))) {
            reply(data);
            assertEquals(INVALID_RESPONSE, failure(() -> provider.query(transaction)));
            sent("GET", "/" + LINK);
        }
        reply(inquiry("CANCELLED", 0));
        assertEquals(PaymentProvider.Status.CANCELLED, provider.query(transaction).status());
        reply(inquiry("UNDERPAID", 100));
        assertEquals(PaymentProvider.Status.PENDING, provider.query(transaction).status());
    }

    @Test
    void rejectsInvalidCheckoutResponse() {
        when(store.claimCreate(123)).thenReturn(true);
        reply(Map.of("orderCode", 124, "amount", 3000, "currency", "VND", "status", "PENDING",
                "paymentLinkId", LINK, "checkoutUrl", "https://pay.payos.vn/web/" + LINK, "qrCode", "synthetic-qr"));
        assertEquals(INVALID_RESPONSE, failure(() -> provider.createCheckout(request())));
        verify(store, never()).saveCheckout(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void checksSignedTransferAndConfirmsFullPaymentWithInquiry() throws Exception {
        useOrder(LINK);
        byte[] callback = envelope(with(sample(), "reference", "fixture-transfer-123")).replaceFirst("\"code\":\"00\"", "\"code\":\"99\"").getBytes(UTF_8);
        reply(inquiry("PENDING", 0));
        assertEquals(PAYMENT_NOT_CONFIRMED, failure(() -> provider.verifyCallback(Map.of(), callback)));
        sent("GET", "/" + LINK);
        reply(with(inquiry("PAID", 3000), "transactions",
                List.of(new TreeMap<>(Map.of("reference", "another-transfer", "amount", 3000)))));
        assertThrows(PaymentProvider.InvalidCallback.class, () -> provider.verifyCallback(Map.of(), callback));
        sent("GET", "/" + LINK);
        reply(with(inquiry("PAID", 3000), "transactions",
                List.of(new TreeMap<>(Map.of("reference", "fixture-transfer-123", "amount", 3000)))));
        var result = provider.verifyCallback(Map.of(), callback);
        assertEquals(transaction, result.transactionId());
        assertEquals(LINK, result.providerTransactionId());
        assertEquals(PaymentProvider.Status.SUCCESS, result.status());
        sent("GET", "/" + LINK);
        verify(store, never()).bindLink(anyLong(), anyString());
    }

    @Test
    void rejectsTamperedMissingAndMismatchedCallbackFields() {
        useOrder(LINK);
        String sample = envelope(sample());
        invalid(sample.replace("3000", "3001"));
        invalid(sample.replace(digest(canonical(sample())), "0".repeat(64)));
        invalid(sample.replace("\"amount\":3000", "\"amount\":3000,\"amount\":3000"));
        for (var entry : Map.of("orderCode", 777, "paymentLinkId", OTHER, "amount", 2999,
                "currency", "USD", "code", "01", "status", "FAILED").entrySet()) {
            invalid(envelope(with(sample(), entry.getKey(), entry.getValue())));
        }
        var missing = sample();
        missing.remove("reference");
        invalid(envelope(missing));
        // Same registration sample with no matching local order.
        when(store.byOrderCode(123)).thenReturn(Optional.empty());
        invalid(sample);
        assertTrue(requests.isEmpty());
        verify(store, never()).allocate(any());
    }

    @Test
    void runtimeBeanRequiresExplicitEnablementAndCompleteConfiguration() {
        var env = new java.util.HashMap<String, Object>(Map.of("PAYOS_CLIENT_ID", "stub-client",
                "PAYOS_API_KEY", "stub-api", "PAYOS_CHECKSUM_KEY", KEY,
                "PAYOS_RETURN_URL", RETURN, "PAYOS_CANCEL_URL", CANCEL));
        assertFalse(configured(env));
        env.put("PAYOS_ENABLED", "true");
        env.remove("PAYOS_API_KEY");
        assertFalse(configured(env));
        env.put("PAYOS_API_KEY", "stub-api");
        assertTrue(configured(env));
    }

    @Test
    void configuredTestAdapterUsesLocalHttpMock() throws Exception {
        var env = new MockEnvironment()
                .withProperty("PAYOS_CLIENT_ID", "stub-client")
                .withProperty("PAYOS_API_KEY", "stub-api")
                .withProperty("PAYOS_CHECKSUM_KEY", KEY)
                .withProperty("PAYOS_RETURN_URL", RETURN)
                .withProperty("PAYOS_CANCEL_URL", CANCEL)
                .withProperty("PAYOS_TEST_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
        assertEquals(URI.create("https://api-merchant.payos.vn"), PayOSConfiguration.providerBaseUri(env));
        env.setActiveProfiles("test");
        var configured = new PayOSConfiguration().payOSPaymentProvider(store, env);
        useOrder(LINK);
        reply(inquiry("PAID", 3000));
        assertEquals(PaymentProvider.Status.SUCCESS, configured.query(transaction).status());
        sent("GET", "/" + LINK);
    }

    @Test
    void testProfileRequiresLoopbackMockOrigin() {
        var env = new MockEnvironment();
        env.setActiveProfiles("test");
        assertThrows(IllegalStateException.class, () -> PayOSConfiguration.providerBaseUri(env));
        for (String url : List.of("https://api-merchant.payos.vn", "http://example.com:8080",
                "http://127.0.0.1:8080/path", "http://127.0.0.1:0", "http://127.0.0.1:65536")) {
            env.setProperty("PAYOS_TEST_BASE_URL", url);
            assertThrows(IllegalArgumentException.class, () -> PayOSConfiguration.providerBaseUri(env));
        }
    }

    private boolean configured(Map<String, Object> env) {
        try (var context = new AnnotationConfigApplicationContext()) {
            var sources = context.getEnvironment().getPropertySources();
            sources.remove("systemEnvironment");
            sources.remove("systemProperties");
            sources.addFirst(new MapPropertySource("test", env));
            context.registerBean(PayOSCheckoutStore.class, () -> store);
            context.register(PayOSConfiguration.class);
            context.refresh();
            return context.getBeanProvider(PaymentProvider.class).getIfAvailable() != null;
        }
    }

    private void invalid(String raw) {
        assertThrows(PaymentProvider.InvalidCallback.class, () -> provider.verifyCallback(Map.of(), raw.getBytes(UTF_8)));
    }

    private PaymentProvider.Failure failure(org.junit.jupiter.api.function.Executable action) {
        return assertThrows(PaymentProvider.Unavailable.class, action).failure();
    }

    private PayOSPaymentProvider adapter(Duration timeout) {
        return new PayOSPaymentProvider(store, HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "stub-client", "stub-api",
                KEY, RETURN, CANCEL, timeout);
    }

    private void useOrder(String link) {
        var order = new PayOSCheckoutStore.Order(transaction, invoice, 123, 3000, "VND", link, null, null);
        when(store.byTransaction(transaction)).thenReturn(Optional.of(order));
        when(store.byOrderCode(123)).thenReturn(Optional.of(order));
    }

    private PaymentProvider.CheckoutRequest request() {
        return new PaymentProvider.CheckoutRequest(transaction, invoice, 3000, "VND");
    }

    private Request sent(String method, String suffix) throws InterruptedException {
        var request = requests.poll(8, TimeUnit.SECONDS);
        assertNotNull(request);
        assertEquals(method, request.method());
        assertEquals("/v2/payment-requests" + suffix, request.path());
        assertEquals("stub-client", request.client());
        assertEquals("stub-api", request.key());
        return request;
    }

    private void reply(Map<String, ?> data) {
        replies.add(new Reply(200, envelope(data), 0));
    }

    private static Map<String, Object> sample() {
        return new TreeMap<>(Map.ofEntries(
                Map.entry("orderCode", 123), Map.entry("amount", 3000), Map.entry("description", "VQRIO123"),
                Map.entry("accountNumber", "12345678"), Map.entry("reference", "TF230204212323"),
                Map.entry("transactionDateTime", "2023-02-04 18:25:00"), Map.entry("currency", "VND"),
                Map.entry("paymentLinkId", LINK), Map.entry("code", "00"), Map.entry("desc", "Thành công"),
                Map.entry("counterAccountBankId", ""), Map.entry("counterAccountBankName", ""),
                Map.entry("counterAccountName", ""), Map.entry("counterAccountNumber", ""),
                Map.entry("virtualAccountName", ""), Map.entry("virtualAccountNumber", "")));
    }

    private static Map<String, Object> inquiry(String status, int paid) {
        return Map.of("id", LINK, "orderCode", 123, "amount", 3000, "amountPaid", paid,
                "amountRemaining", 3000 - paid, "status", status, "transactions", java.util.List.of());
    }

    private static Map<String, Object> with(Map<String, Object> original, String field, Object value) {
        var copy = new TreeMap<>(original);
        copy.put(field, value);
        return copy;
    }

    private static String envelope(Map<String, ?> data) {
        return "{\"code\":\"00\",\"success\":true,\"data\":" + JSON.writeValueAsString(data)
                + ",\"signature\":\"" + digest(canonical(data)) + "\"}";
    }

    private static String canonical(Map<String, ?> data) {
        return new TreeMap<>(data).entrySet().stream().map(entry -> entry.getKey() + "="
                        + (entry.getValue() instanceof List<?> ? JSON.writeValueAsString(entry.getValue()) : entry.getValue()))
                .collect(Collectors.joining("&"));
    }

    private static String digest(String value) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(KEY.getBytes(UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(value.getBytes(UTF_8)));
        } catch (java.security.GeneralSecurityException ex) {
            throw new AssertionError(ex);
        }
    }
}
