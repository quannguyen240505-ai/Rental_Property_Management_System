package com.rental.payment.integration;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface PaymentProvider {
    String name();

    default boolean supportsTenantCheckout() { return true; }

    // Implementations use transactionId as the stable merchant reference / provider retry key.
    Checkout createCheckout(CheckoutRequest request) throws Unavailable;

    // Implementations must reject unauthenticated callbacks before returning a result.
    VerifiedResult verifyCallback(Map<String, List<String>> headers, byte[] body)
            throws InvalidCallback, Unavailable;

    VerifiedResult query(UUID transactionId) throws Unavailable;

    enum Status { PENDING, SUCCESS, FAILED, CANCELLED }

    record CheckoutRequest(UUID transactionId, UUID invoiceId, long amount, String currency) {}
    record Checkout(URI url, String providerTransactionId) {}
    record VerifiedResult(UUID transactionId, String providerTransactionId, long amount,
                          String currency, Status status) {}

    class InvalidCallback extends RuntimeException {}
    enum Failure {
        UNKNOWN, INVALID_REQUEST, UNKNOWN_TRANSACTION, TIMEOUT, CONNECTION, RATE_LIMITED, REJECTED,
        UPSTREAM, INVALID_RESPONSE, CHECKOUT_DETAILS_UNAVAILABLE, PAYMENT_NOT_CONFIRMED
    }

    class Unavailable extends RuntimeException {
        private final Failure failure;

        public Unavailable() { this(Failure.UNKNOWN); }

        public Unavailable(Failure failure) {
            super(failure.name());
            this.failure = failure;
        }

        public Failure failure() { return failure; }
    }
}
