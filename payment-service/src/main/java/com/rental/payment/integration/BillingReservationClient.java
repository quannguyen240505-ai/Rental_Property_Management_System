package com.rental.payment.integration;

import java.util.UUID;

/** Internal Payment-to-Billing port. No production bean is registered until workload authorization is available. */
public interface BillingReservationClient {
    enum Status { RESERVED, CHECKOUT_STARTED, RELEASED, REJECTED }

    record Request(UUID invoiceId, UUID paymentTransactionId, UUID tenantUserId, long amount, String currency) {}

    record Reservation(UUID reservationId, Request request, Status status, String resolutionReason) {}

    Reservation reserve(Request request) throws Unavailable;

    java.util.Optional<Reservation> find(UUID transactionId) throws Unavailable;

    Reservation prepareCheckout(UUID transactionId, UUID reservationId) throws Unavailable;

    class Unavailable extends RuntimeException {}
}
