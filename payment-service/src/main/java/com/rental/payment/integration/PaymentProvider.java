package com.rental.payment.integration;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public interface PaymentProvider {
    String name();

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
    class Unavailable extends RuntimeException {}
}
