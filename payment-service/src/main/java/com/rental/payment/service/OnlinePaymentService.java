package com.rental.payment.service;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.integration.BillingInvoiceClient;
import com.rental.payment.integration.BillingReservationClient;
import com.rental.payment.integration.PaymentProvider;
import com.rental.payment.repository.OnlinePaymentRepository;
import com.rental.payment.repository.OnlinePaymentRepository.Transaction;

@Service
public class OnlinePaymentService {
    private static final Set<String> PAYABLE = Set.of("ISSUED", "PARTIALLY_PAID", "OVERDUE");
    private static final Set<String> VERIFIED_ZERO_FUNDS = Set.of("VERIFIED_ZERO_FUNDS_CANCELLED",
            "VERIFIED_ZERO_FUNDS_EXPIRED", "VERIFIED_ZERO_FUNDS_FAILED");
    private final BillingInvoiceClient billing;
    private final OnlinePaymentRepository payments;
    private final ObjectProvider<PaymentProvider> providers;
    private final Optional<BillingReservationClient> reservations;

    public OnlinePaymentService(BillingInvoiceClient billing, OnlinePaymentRepository payments,
                                ObjectProvider<PaymentProvider> providers,
                                Optional<BillingReservationClient> reservations) {
        this.billing = billing;
        this.payments = payments;
        this.providers = providers;
        this.reservations = reservations;
    }

    // Each local write commits before any subsequent call to Billing or the payment provider.
    public Transaction start(UUID invoiceId, long amount, UUID key, Authentication authentication) {
        var actor = tenant(authentication);
        return exposeEligibleQr(startTransaction(invoiceId, amount, key, actor), actor);
    }

    private Transaction startTransaction(UUID invoiceId, long amount, UUID key, BearerTokenAuthentication actor) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Online checkout must run outside a database transaction");
        }
        UUID tenantId = tenantId(actor);
        if (invoiceId == null || key == null || amount <= 0) {
            throw reject(HttpStatus.BAD_REQUEST, "INVALID_PAYMENT_REQUEST");
        }

        var previous = payments.findByKey(tenantId, key.toString());
        if (previous.isPresent()) {
            return resume(match(previous.get(), invoiceId, amount), actor);
        }

        var invoice = billing.find(invoiceId, actor);
        if (invoice == null || !invoiceId.equals(invoice.id()) || invoice.propertyId() == null
                || invoice.tenantUserId() == null || invoice.status() == null || invoice.outstandingAmount() == null) {
            throw reject(HttpStatus.SERVICE_UNAVAILABLE, "INVALID_BILLING_CONTEXT");
        }
        if (!tenantId.equals(invoice.tenantUserId())) {
            throw reject(HttpStatus.FORBIDDEN, "INVOICE_ACCESS_REJECTED");
        }
        if (!PAYABLE.contains(invoice.status()) || invoice.outstandingAmount() <= 0) {
            throw reject(HttpStatus.CONFLICT, "INVOICE_NOT_PAYABLE");
        }
        if (amount != invoice.outstandingAmount()) {
            throw reject(HttpStatus.CONFLICT, "PAYMENT_AMOUNT_MUST_MATCH_OUTSTANDING");
        }
        PaymentProvider provider = providers.getIfUnique();
        if (provider == null || !provider.supportsTenantCheckout()) {
            throw reject(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROVIDER_UNAVAILABLE");
        }
        requireReservations();
        if (payments.hasUnresolved(invoiceId)) {
            var concurrent = payments.findByKey(tenantId, key.toString());
            if (concurrent.isPresent()) return resume(match(concurrent.get(), invoiceId, amount), actor);
            throw reject(HttpStatus.CONFLICT, "INVOICE_CHECKOUT_IN_PROGRESS");
        }

        UUID id = UUID.randomUUID();
        try {
            payments.insert(id, invoiceId, tenantId, invoice.propertyId(), amount, provider.name(), key.toString());
        } catch (DuplicateKeyException ex) {
            return payments.findByKey(tenantId, key.toString())
                    .map(row -> resume(match(row, invoiceId, amount), actor))
                    .orElseThrow(() -> reject(HttpStatus.CONFLICT, "INVOICE_CHECKOUT_IN_PROGRESS"));
        }

        return resume(lookup(id, actor), actor);
    }

    private Transaction resume(Transaction row, BearerTokenAuthentication actor) {
        if (!"PENDING".equals(row.status())) return row;
        var progress = payments.reservationProgress(row.id());
        if (!progress.managed()) return row;
        var request = new BillingReservationClient.Request(
                row.invoiceId(), row.id(), tenantId(actor), row.amount(), row.currency());
        if (progress.createClaimed()) return reconcileClaimed(row, actor, progress.reservationId(), request);

        var provider = providers.getIfUnique();
        if (provider == null || !provider.supportsTenantCheckout() || !row.provider().equals(provider.name())) {
            throw reject(HttpStatus.SERVICE_UNAVAILABLE, "PAYMENT_PROVIDER_UNAVAILABLE");
        }
        var client = requireReservations();
        try {
            var reservation = client.reserve(request);
            validateReservation(request, progress.reservationId(), reservation);
            if (isClosed(reservation)) throw close(row, reservation);
            payments.linkReservation(row.id(), reservation.reservationId());
            var linked = payments.reservationProgress(row.id());
            if (!reservation.reservationId().equals(linked.reservationId())) {
                throw reject(HttpStatus.SERVICE_UNAVAILABLE, "INVALID_BILLING_RESERVATION");
            }
            if (linked.createClaimed()) return lookup(row.id(), actor);

            var prepared = client.prepareCheckout(row.id(), reservation.reservationId());
            validateReservation(request, reservation.reservationId(), prepared);
            if (isClosed(prepared)) throw close(row, prepared);
            if (prepared.status() != BillingReservationClient.Status.CHECKOUT_STARTED) {
                throw reject(HttpStatus.SERVICE_UNAVAILABLE, "INVALID_BILLING_RESERVATION");
            }
            if (!payments.claimProviderCreate(row.id(), reservation.reservationId())) return lookup(row.id(), actor);
        } catch (BillingReservationClient.Unavailable ex) {
            throw reject(HttpStatus.SERVICE_UNAVAILABLE, "BILLING_RESERVATION_UNAVAILABLE");
        }

        try {
            var checkout = provider.createCheckout(new PaymentProvider.CheckoutRequest(
                    row.id(), row.invoiceId(), row.amount(), row.currency()));
            if (checkout != null && checkout.url() != null && "https".equalsIgnoreCase(checkout.url().getScheme())
                    && checkout.url().getHost() != null && checkout.url().getRawUserInfo() == null
                    && checkout.url().toASCIIString().length() <= 2048
                    && (checkout.providerTransactionId() == null
                        || checkout.providerTransactionId().length() <= 100)) {
                payments.storeCheckout(row.id(), checkout.url().toASCIIString(), checkout.providerTransactionId());
            }
        } catch (PaymentProvider.Unavailable | DuplicateKeyException ex) {
            // The provider may have accepted the request. Keep PENDING and retain the Billing reservation.
        }
        return lookup(row.id(), actor);
    }

    private Transaction reconcileClaimed(Transaction row, BearerTokenAuthentication actor, UUID reservationId,
                                         BillingReservationClient.Request request) {
        if (reservations.isEmpty()) return row;
        try {
            var known = reservations.get().findForReconciliation(row.id());
            if (known.isEmpty()) return row;
            var reservation = known.get();
            validateReservation(request, reservationId, reservation);
            if (reservation.status() == BillingReservationClient.Status.RELEASED && reservation.resolutionReason() != null
                    && VERIFIED_ZERO_FUNDS.contains(reservation.resolutionReason())) {
                payments.closeAfterVerifiedRelease(row.id(), reservationId);
                return lookup(row.id(), actor);
            }
        } catch (BillingReservationClient.Unavailable ex) {
            // Continue to expose the previously saved state while Billing is unavailable.
        }
        return row;
    }

    private BillingReservationClient requireReservations() {
        return reservations.orElseThrow(() -> reject(HttpStatus.SERVICE_UNAVAILABLE, "BILLING_RESERVATION_UNAVAILABLE"));
    }

    private boolean isClosed(BillingReservationClient.Reservation reservation) {
        return reservation.status() == BillingReservationClient.Status.REJECTED
                || reservation.status() == BillingReservationClient.Status.RELEASED;
    }

    private ResponseStatusException close(Transaction row, BillingReservationClient.Reservation reservation) {
        payments.closeWithoutProvider(row.id());
        String reason = switch (reservation.resolutionReason() == null ? "" : reservation.resolutionReason()) {
            case "INVOICE_NOT_PAYABLE", "PAYMENT_AMOUNT_MUST_MATCH_OUTSTANDING", "INVOICE_RESERVATION_IN_PROGRESS" ->
                    reservation.resolutionReason();
            default -> "BILLING_RESERVATION_CLOSED";
        };
        return reject(HttpStatus.CONFLICT, reason);
    }

    private void validateReservation(BillingReservationClient.Request expected, UUID linkedId,
                                     BillingReservationClient.Reservation reservation) {
        if (reservation == null || reservation.reservationId() == null || reservation.status() == null
                || !expected.equals(reservation.request())
                || (linkedId != null && !linkedId.equals(reservation.reservationId()))) {
            throw reject(HttpStatus.SERVICE_UNAVAILABLE, "INVALID_BILLING_RESERVATION");
        }
    }


    public Transaction find(UUID id, Authentication authentication) {
        var actor = tenant(authentication);
        return exposeEligibleQr(lookup(id, actor), actor);
    }

    private Transaction lookup(UUID id, BearerTokenAuthentication actor) {
        return payments.findById(tenantId(actor), id)
                .orElseThrow(() -> reject(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND"));
    }

    private Transaction exposeEligibleQr(Transaction row, BearerTokenAuthentication actor) {
        if (row.qrPayload() == null) return row;
        if (reservations.isEmpty()) return row.withoutQr();

        var expected = new BillingReservationClient.Request(
                row.invoiceId(), row.id(), tenantId(actor), row.amount(), row.currency());
        var linkedId = payments.reservationProgress(row.id()).reservationId();
        if (linkedId == null) return row.withoutQr();
        try {
            return reservations.get().find(row.id()).filter(reservation ->
                    linkedId.equals(reservation.reservationId()) && expected.equals(reservation.request())
                    && reservation.status() == BillingReservationClient.Status.CHECKOUT_STARTED)
                    .map(reservation -> row).orElseGet(row::withoutQr);
        } catch (BillingReservationClient.Unavailable ex) {
            return row.withoutQr();
        }
    }

    private Transaction match(Transaction existing, UUID invoice, long amount) {
        if (!invoice.equals(existing.invoiceId()) || amount != existing.amount()) {
            throw reject(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED");
        }
        return existing;
    }

    private BearerTokenAuthentication tenant(Authentication authentication) {
        if (!(authentication instanceof BearerTokenAuthentication actor) || !actor.isAuthenticated()) {
            throw reject(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        }
        if (actor.getAuthorities().stream().noneMatch(a -> "ROLE_TENANT".equals(a.getAuthority()))) {
            throw reject(HttpStatus.FORBIDDEN, "FORBIDDEN");
        }
        return actor;
    }

    private UUID tenantId(BearerTokenAuthentication actor) {
        try {
            return UUID.fromString(actor.getName());
        } catch (IllegalArgumentException ex) {
            throw reject(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED");
        }
    }

    private ResponseStatusException reject(HttpStatus status, String code) {
        return new ResponseStatusException(status, code);
    }
}
