package com.rental.payment.integration;

import java.util.UUID;

/** Internal Payment-to-Billing port. No production bean is registered until workload authorization is available. */
public interface BillingReservationClient {
    enum Status { RESERVED, CHECKOUT_STARTED, RELEASED, REJECTED }

    enum TerminalStatus { CANCELLED, EXPIRED, FAILED }

    record Request(UUID invoiceId, UUID paymentTransactionId, UUID tenantUserId, long amount, String currency) {}

    record Reservation(UUID reservationId, Request request, Status status, String resolutionReason) {}

    record Release(UUID reservationId, UUID paymentTransactionId, TerminalStatus status, long amountReceived,
                   String evidenceReference) {}

    Reservation reserve(Request request) throws Unavailable;

    java.util.Optional<Reservation> find(UUID transactionId) throws Unavailable;

    default java.util.Optional<Reservation> findForReconciliation(UUID transactionId) throws Unavailable {
        return find(transactionId);
    }

    Reservation prepareCheckout(UUID transactionId, UUID reservationId) throws Unavailable;

    Reservation releaseAfterVerifiedClosure(UUID transactionId, Release release) throws Unavailable;

    class Unavailable extends RuntimeException {
        public Unavailable() {}
        public Unavailable(Throwable cause) { super(cause); }
    }
}
