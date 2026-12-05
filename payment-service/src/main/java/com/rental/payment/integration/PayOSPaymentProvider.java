package com.rental.payment.integration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class PayOSPaymentProvider implements PaymentProvider {
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    private static final int MAX_BODY = 256 * 1024;
    private static final String PATH = "/v2/payment-requests";
    private static final String DESCRIPTION = "TIEN NHA";
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private final PayOSCheckoutStore store;
    private final HttpClient http;
    private final URI baseUri;
    private final String clientId;
    private final String apiKey;
    private final PayOSSignature signature;
    private final String returnUrl;
    private final String cancelUrl;
    private final Duration timeout;

    PayOSPaymentProvider(PayOSCheckoutStore store, HttpClient http, URI baseUri, String clientId, String apiKey,
                         String checksumKey, String returnUrl, String cancelUrl, Duration timeout) {
        this.store = store;
        this.http = http;
        this.baseUri = baseUri;
        this.clientId = clientId;
        this.apiKey = apiKey;
        this.signature = new PayOSSignature(JSON, checksumKey);
        this.returnUrl = returnUrl;
        this.cancelUrl = cancelUrl;
        this.timeout = timeout;
    }

    @Override
    public String name() {
        return "PAYOS";
    }

    @Override
    public boolean supportsTenantCheckout() {
        return false;
    }

    @Override
    public Checkout createCheckout(CheckoutRequest request) {
        // Allocation and the attempt marker must commit before any network I/O.
        if (TransactionSynchronizationManager.isActualTransactionActive() || request == null
                || request.transactionId() == null || request.amount() <= 0
                || request.amount() > MAX_SAFE_INTEGER || !"VND".equals(request.currency())) {
            throw new Unavailable(Failure.INVALID_REQUEST);
        }
        store.allocate(request.transactionId());
        var order = findOrder(request.transactionId());
        if (!order.invoiceId().equals(request.invoiceId()) || order.amount() != request.amount()
                || !order.currency().equals(request.currency()) || order.orderCode() <= 0
                || order.orderCode() > MAX_SAFE_INTEGER) {
            throw new Unavailable(Failure.INVALID_REQUEST);
        }
        if (order.url() != null) {
            return checkout(order);
        }
        if (!store.claimCreate(order.orderCode())) {
            order = findOrder(request.transactionId());
            if (order.url() != null) {
                return checkout(order);
            }
            query(order.transactionId());
            // Inquiry returns status and link ID. It cannot recover checkout URL or QR.
            throw new Unavailable(Failure.CHECKOUT_DETAILS_UNAVAILABLE);
        }
        String digest = signature.sign("amount=" + order.amount() + "&cancelUrl=" + cancelUrl
                + "&description=" + DESCRIPTION + "&orderCode=" + order.orderCode() + "&returnUrl=" + returnUrl);
        var body = Map.of("amount", order.amount(), "cancelUrl", cancelUrl, "description", DESCRIPTION,
                "orderCode", order.orderCode(), "returnUrl", returnUrl, "signature", digest);
        try {
            var data = exchange(PATH, JSON.writeValueAsString(body));
            String link = linkId(data, "paymentLinkId");
            String url = requiredText(data, "checkoutUrl");
            String qr = requiredText(data, "qrCode");
            if (requiredLong(data, "orderCode") != order.orderCode() || requiredLong(data, "amount") != order.amount()
                    || !order.currency().equals(requiredText(data, "currency"))
                    || !"PENDING".equals(requiredText(data, "status")) || !httpsUrl(url)
                    || !"pay.payos.vn".equalsIgnoreCase(URI.create(url).getHost()) || qr.length() > 4096
                    || !store.saveCheckout(order.orderCode(), link, url, qr)) {
                throw new Unavailable(Failure.INVALID_RESPONSE);
            }
            return new Checkout(URI.create(url), link);
        } catch (IllegalArgumentException | DuplicateKeyException ex) {
            throw new Unavailable(Failure.INVALID_RESPONSE);
        }
    }

    private Checkout checkout(PayOSCheckoutStore.Order order) {
        return new Checkout(URI.create(order.url()), order.linkId());
    }

    @Override
    public VerifiedResult verifyCallback(Map<String, List<String>> headers, byte[] body) {
        PayOSCheckoutStore.Order order;
        String link;
        try {
            if (body == null || body.length > MAX_BODY) throw new IllegalArgumentException();
            var data = signature.verifiedData(JSON.readTree(body));
            long code = requiredLong(data, "orderCode");
            order = store.byOrderCode(code).orElseThrow(InvalidCallback::new);
            link = linkId(data, "paymentLinkId");
            requiredText(data, "reference");
            requiredText(data, "transactionDateTime");
            if (!"00".equals(requiredText(data, "code"))
                    || (data.has("status") && !"PAID".equals(requiredText(data, "status")))
                    || !order.currency().equals(requiredText(data, "currency"))
                    || requiredLong(data, "amount") != order.amount()
                    || (order.linkId() != null && !order.linkId().equals(link))) {
                throw new InvalidCallback();
            }
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException ex) {
            throw new InvalidCallback();
        }
        // Signed webhook data describes a transfer. The authenticated inquiry confirms the link's total and state.
        var result = inquire(order);
        if (!link.equals(result.providerTransactionId())) throw new InvalidCallback();
        if (result.status() == Status.PENDING) throw new Unavailable(Failure.PAYMENT_NOT_CONFIRMED);
        if (result.status() != Status.SUCCESS) throw new InvalidCallback();
        return result;
    }

    @Override
    public VerifiedResult query(UUID transactionId) {
        var order = findOrder(transactionId);
        var result = inquire(order);
        try {
            if (order.linkId() == null && !store.bindLink(order.orderCode(), result.providerTransactionId())) {
                throw new Unavailable(Failure.INVALID_RESPONSE);
            }
        } catch (DuplicateKeyException ex) {
            throw new Unavailable(Failure.INVALID_RESPONSE);
        }
        return result;
    }

    private PayOSCheckoutStore.Order findOrder(UUID transactionId) {
        return store.byTransaction(transactionId).orElseThrow(() -> new Unavailable(Failure.UNKNOWN_TRANSACTION));
    }

    private VerifiedResult inquire(PayOSCheckoutStore.Order order) {
        String identifier = order.linkId() == null ? Long.toString(order.orderCode()) : order.linkId();
        try {
            var data = exchange(PATH + "/" + identifier, null);
            String link = linkId(data, "id");
            long paid = requiredLong(data, "amountPaid");
            long remaining = requiredLong(data, "amountRemaining");
            if (!"VND".equals(order.currency()) || requiredLong(data, "orderCode") != order.orderCode()
                    || requiredLong(data, "amount") != order.amount()
                    || (data.has("currency") && !order.currency().equals(requiredText(data, "currency")))
                    || (order.linkId() != null && !order.linkId().equals(link))
                    || paid < 0 || remaining < 0 || paid > order.amount() || remaining != order.amount() - paid) {
                throw new Unavailable(Failure.INVALID_RESPONSE);
            }
            Status status = switch (requiredText(data, "status")) {
                case "PENDING", "PROCESSING", "UNDERPAID" -> Status.PENDING;
                case "PAID" -> {
                    if (paid != order.amount() || remaining != 0) throw new Unavailable(Failure.INVALID_RESPONSE);
                    yield Status.SUCCESS;
                }
                case "CANCELLED", "EXPIRED" -> paid == 0 ? Status.CANCELLED : Status.PENDING;
                case "FAILED" -> paid == 0 ? Status.FAILED : Status.PENDING;
                default -> throw new Unavailable(Failure.INVALID_RESPONSE);
            };
            return new VerifiedResult(order.transactionId(), link, order.amount(), order.currency(), status);
        } catch (IllegalArgumentException ex) {
            throw new Unavailable(Failure.INVALID_RESPONSE);
        }
    }

    private JsonNode exchange(String path, String body) {
        var builder = HttpRequest.newBuilder(baseUri.resolve(path)).timeout(timeout)
                .header("x-client-id", clientId).header("x-api-key", apiKey).header("Accept", "application/json");
        if (body != null) {
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        try {
            var response = http.send(builder.build(), info -> info.statusCode() == 200
                    ? HttpResponse.BodySubscribers.limiting(HttpResponse.BodySubscribers.ofByteArray(), MAX_BODY)
                    : HttpResponse.BodySubscribers.replacing(new byte[0]));
            int code = response.statusCode();
            if (code == 429) throw new Unavailable(Failure.RATE_LIMITED);
            if (code >= 500) throw new Unavailable(Failure.UPSTREAM);
            if (code >= 400) throw new Unavailable(Failure.REJECTED);
            if (code != 200 || response.body().length > MAX_BODY) throw new Unavailable(Failure.INVALID_RESPONSE);
            var envelope = JSON.readTree(response.body());
            if (!"00".equals(requiredText(envelope, "code"))) throw new Unavailable(Failure.REJECTED);
            return signature.verifiedData(envelope);
        } catch (HttpTimeoutException ex) {
            throw new Unavailable(Failure.TIMEOUT);
        } catch (IOException ex) {
            throw new Unavailable(Failure.CONNECTION);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Unavailable(Failure.CONNECTION);
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException ex) {
            throw new Unavailable(Failure.INVALID_RESPONSE);
        }
    }

    static String requiredText(JsonNode object, String field) {
        var value = object == null ? null : object.get(field);
        if (value == null || !value.isString() || value.stringValue().isBlank()) throw new IllegalArgumentException();
        return value.stringValue();
    }

    private static long requiredLong(JsonNode object, String field) {
        var value = object.get(field);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToLong()) throw new IllegalArgumentException();
        return value.longValue();
    }

    private static String linkId(JsonNode node, String field) {
        String value = requiredText(node, field);
        if (!value.matches("[a-fA-F0-9]{32}|[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    static boolean httpsUrl(String value) {
        if (value == null || value.length() > 2048) return false;
        try {
            URI uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
