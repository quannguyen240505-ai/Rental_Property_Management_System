package com.rental.payment.integration;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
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
    private final boolean tenantCheckoutEnabled;

    PayOSPaymentProvider(PayOSCheckoutStore store, HttpClient http, URI baseUri, String clientId, String apiKey,
                         String checksumKey, String returnUrl, String cancelUrl, Duration timeout) {
        this(store, http, baseUri, clientId, apiKey, checksumKey,
                returnUrl, cancelUrl, timeout, false);
    }

    PayOSPaymentProvider(PayOSCheckoutStore store, HttpClient http, URI baseUri, String clientId, String apiKey,
                         String checksumKey, String returnUrl, String cancelUrl, Duration timeout,
                         boolean tenantCheckoutEnabled) {
        this.store = store;
        this.http = http;
        this.baseUri = baseUri;
        this.clientId = clientId;
        this.apiKey = apiKey;
        this.signature = new PayOSSignature(JSON, checksumKey);
        this.returnUrl = returnUrl;
        this.cancelUrl = cancelUrl;
        this.timeout = timeout;
        this.tenantCheckoutEnabled = tenantCheckoutEnabled;
    }

    @Override
    public String name() {
        return "PAYOS";
    }

    @Override
    public boolean supportsTenantCheckout() {
        return tenantCheckoutEnabled;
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

    record SignedTransfer(long orderCode, String linkId, long amount, String currency,
                          String reference, String fingerprint, boolean registrationProbe) {}

    enum InquiryOutcome { EXACT, WAIT, PARTIAL, OVERPAID, TERMINAL_FUNDS, ZERO_FUNDS, INCONSISTENT, UNKNOWN }

    record Inquiry(UUID transactionId, long orderCode, String linkId, long expectedAmount, String currency,
                   long receivedAmount, String providerStatus, InquiryOutcome outcome, Map<String, Long> transfers) {}

    SignedTransfer verifySignedTransfer(byte[] body) {
        try {
            if (body == null || body.length > MAX_BODY) throw new IllegalArgumentException();
            var data = signature.verifiedData(JSON.readTree(body));
            long order = requiredLong(data, "orderCode");
            long amount = requiredLong(data, "amount");
            String link = linkId(data, "paymentLinkId");
            String currency = requiredText(data, "currency");
            String reference = transferReference(data);
            String timestamp = requiredText(data, "transactionDateTime");
            if (order <= 0 || order > MAX_SAFE_INTEGER || amount <= 0 || amount > MAX_SAFE_INTEGER
                    || !currency.matches("[A-Z]{3}") || timestamp.length() > 40
                    || !"00".equals(requiredText(data, "code"))
                    || (data.has("status") && !"PAID".equals(requiredText(data, "status")))) {
                throw new IllegalArgumentException();
            }
            boolean probe = order == 123 && amount == 3000 && currency.equals("VND")
                    && link.equals("124c33293c43417ab7879e14c8d9eb18")
                    && reference.equals("TF230204212323") && timestamp.equals("2023-02-04 18:25:00");
            return new SignedTransfer(order, link, amount, currency, reference, fingerprint(body), probe);
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException ex) {
            throw new InvalidCallback();
        }
    }

    private static String fingerprint(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    @Override
    public VerifiedResult verifyCallback(Map<String, List<String>> headers, byte[] body) {
        var signed = verifySignedTransfer(body);
        if (signed.registrationProbe()) throw new InvalidCallback();
        var order = store.byOrderCode(signed.orderCode()).orElseThrow(InvalidCallback::new);
        if (!order.currency().equals(signed.currency()) || order.amount() != signed.amount()
                || (order.linkId() != null && !order.linkId().equals(signed.linkId()))) {
            throw new InvalidCallback();
        }
        var evidence = inquire(order);
        if (!signed.linkId().equals(evidence.linkId())) throw new InvalidCallback();
        var result = asVerifiedResult(evidence);
        if (result.status() == Status.PENDING) throw new Unavailable(Failure.PAYMENT_NOT_CONFIRMED);
        if (result.status() != Status.SUCCESS) throw new InvalidCallback();
        if (evidence.transfers().isEmpty()) throw new Unavailable(Failure.PAYMENT_NOT_CONFIRMED);
        if (!java.util.Objects.equals(evidence.transfers().get(signed.reference()), signed.amount())) {
            throw new InvalidCallback();
        }
        return result;
    }

    @Override
    public VerifiedResult query(UUID transactionId) {
        return asVerifiedResult(queryEvidence(transactionId));
    }

    Inquiry queryEvidence(UUID transactionId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Provider inquiry must run outside a database transaction");
        }
        var order = findOrder(transactionId);
        var result = inquire(order);
        try {
            if (order.linkId() == null && !store.bindLink(order.orderCode(), result.linkId())) {
                throw new Unavailable(Failure.INVALID_RESPONSE);
            }
        } catch (DuplicateKeyException ex) {
            throw new Unavailable(Failure.INVALID_RESPONSE);
        }
        return result;
    }

    private VerifiedResult asVerifiedResult(Inquiry evidence) {
        Status status = switch (evidence.outcome()) {
            case EXACT -> Status.SUCCESS;
            case WAIT, PARTIAL, TERMINAL_FUNDS -> Status.PENDING;
            case ZERO_FUNDS -> "FAILED".equals(evidence.providerStatus()) ? Status.FAILED : Status.CANCELLED;
            default -> throw new Unavailable(Failure.INVALID_RESPONSE);
        };
        return new VerifiedResult(evidence.transactionId(), evidence.linkId(), evidence.expectedAmount(),
                evidence.currency(), status);
    }

    private PayOSCheckoutStore.Order findOrder(UUID transactionId) {
        return store.byTransaction(transactionId).orElseThrow(() -> new Unavailable(Failure.UNKNOWN_TRANSACTION));
    }

    private Inquiry inquire(PayOSCheckoutStore.Order order) {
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
                    || paid < 0 || paid > MAX_SAFE_INTEGER || remaining < 0) {
                throw new Unavailable(Failure.INVALID_RESPONSE);
            }
            String status = requiredText(data, "status");
            var transfers = readTransfers(data);
            var outcome = classify(order.amount(), paid, remaining, status);
            if (!transfers.isEmpty() && !matchesTransferTotal(transfers, paid)) {
                outcome = InquiryOutcome.INCONSISTENT;
            }
            return new Inquiry(order.transactionId(), order.orderCode(), link, order.amount(), order.currency(),
                    paid, status.matches("[A-Z_]{1,40}") ? status : "UNKNOWN", outcome, transfers);
        } catch (IllegalArgumentException ex) {
            throw new Unavailable(Failure.INVALID_RESPONSE);
        }
    }

    private InquiryOutcome classify(long expected, long paid, long remaining, String status) {
        if (paid > expected) return InquiryOutcome.OVERPAID;
        if (remaining != expected - paid) return InquiryOutcome.INCONSISTENT;
        return switch (status) {
            case "PAID" -> paid == expected ? InquiryOutcome.EXACT : InquiryOutcome.INCONSISTENT;
            case "PENDING", "PROCESSING", "UNDERPAID" -> {
                if (paid == 0) yield InquiryOutcome.WAIT;
                yield paid < expected ? InquiryOutcome.PARTIAL : InquiryOutcome.INCONSISTENT;
            }
            case "CANCELLED", "EXPIRED", "FAILED" -> paid == 0 ? InquiryOutcome.ZERO_FUNDS : InquiryOutcome.TERMINAL_FUNDS;
            default -> InquiryOutcome.UNKNOWN;
        };
    }

    private boolean matchesTransferTotal(Map<String, Long> transfers, long paid) {
        long sum = 0;
        for (long amount : transfers.values()) {
            if (amount > paid - sum) return false;
            sum += amount;
        }
        return sum == paid;
    }

    private Map<String, Long> readTransfers(JsonNode data) {
        var rows = data.get("transactions");
        if (rows == null || rows.isNull() || (rows.isObject() && rows.isEmpty())) return Map.of();
        if (!rows.isArray()) throw new IllegalArgumentException();
        var transfers = new HashMap<String, Long>();
        for (var row : rows) {
            String reference = transferReference(row);
            long amount = requiredLong(row, "amount");
            if (amount <= 0 || amount > MAX_SAFE_INTEGER || transfers.putIfAbsent(reference, amount) != null) {
                throw new IllegalArgumentException();
            }
        }
        return Map.copyOf(transfers);
    }

    private String transferReference(JsonNode row) {
        String reference = requiredText(row, "reference");
        if (!reference.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,119}")) throw new IllegalArgumentException();
        return reference;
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
