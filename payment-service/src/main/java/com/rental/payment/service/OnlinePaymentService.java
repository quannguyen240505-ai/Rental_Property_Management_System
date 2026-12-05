package com.rental.payment.service;

import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.integration.BillingInvoiceClient;
import com.rental.payment.integration.PaymentProvider;
import com.rental.payment.repository.OnlinePaymentRepository;
import com.rental.payment.repository.OnlinePaymentRepository.Transaction;

@Service
public class OnlinePaymentService {
    private static final Set<String> PAYABLE = Set.of("ISSUED", "PARTIALLY_PAID", "OVERDUE");
    private final BillingInvoiceClient billing;
    private final OnlinePaymentRepository payments;
    private final ObjectProvider<PaymentProvider> providers;

    public OnlinePaymentService(BillingInvoiceClient billing, OnlinePaymentRepository payments,
                                ObjectProvider<PaymentProvider> providers) {
        this.billing = billing;
        this.payments = payments;
        this.providers = providers;
    }

    // The insert commits before contacting the provider. Only its winner may call checkout.
    public Transaction start(UUID invoiceId, long amount, UUID key, Authentication authentication) {
        var actor = tenant(authentication);
        UUID tenantId = tenantId(actor);
        if (invoiceId == null || key == null || amount <= 0) {
            throw reject(HttpStatus.BAD_REQUEST, "INVALID_PAYMENT_REQUEST");
        }

        var previous = payments.findByKey(tenantId, key.toString());
        if (previous.isPresent()) {
            return match(previous.get(), invoiceId, amount);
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
        if (payments.hasUnresolved(invoiceId)) {
            var concurrent = payments.findByKey(tenantId, key.toString());
            if (concurrent.isPresent()) return match(concurrent.get(), invoiceId, amount);
            throw reject(HttpStatus.CONFLICT, "INVOICE_CHECKOUT_IN_PROGRESS");
        }

        UUID id = UUID.randomUUID();
        try {
            payments.insert(id, invoiceId, tenantId, invoice.propertyId(), amount, provider.name(), key.toString());
        } catch (DuplicateKeyException ex) {
            return payments.findByKey(tenantId, key.toString())
                    .map(row -> match(row, invoiceId, amount))
                    .orElseThrow(() -> reject(HttpStatus.CONFLICT, "INVOICE_CHECKOUT_IN_PROGRESS"));
        }

        try {
            var checkout = provider.createCheckout(new PaymentProvider.CheckoutRequest(id, invoiceId, amount, "VND"));
            if (checkout != null && checkout.url() != null && "https".equalsIgnoreCase(checkout.url().getScheme())
                    && checkout.url().getHost() != null && checkout.url().getRawUserInfo() == null
                    && checkout.url().toASCIIString().length() <= 2048
                    && (checkout.providerTransactionId() == null
                        || checkout.providerTransactionId().length() <= 100)) {
                payments.storeCheckout(id, checkout.url().toASCIIString(), checkout.providerTransactionId());
            }
        } catch (PaymentProvider.Unavailable | DuplicateKeyException ex) {
            // The provider may have accepted the request. Keep PENDING for reconciliation by merchant reference.
        }
        return find(id, actor);
    }

    public Transaction find(UUID id, Authentication authentication) {
        return payments.findById(tenantId(tenant(authentication)), id)
                .orElseThrow(() -> reject(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND"));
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
