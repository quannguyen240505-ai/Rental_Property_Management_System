package com.rental.payment;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.web.server.ResponseStatusException;
import com.rental.payment.integration.BillingInvoiceClient;
import com.rental.payment.integration.BillingReservationClient;
import com.rental.payment.repository.OnlinePaymentRepository.ReservationProgress;
import com.rental.payment.integration.PaymentProvider;
import com.rental.payment.repository.OnlinePaymentRepository;
import com.rental.payment.repository.OnlinePaymentRepository.Transaction;
import com.rental.payment.service.OnlinePaymentService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OnlinePaymentServiceTest {
    private final UUID invoice = UUID.randomUUID();
    private final UUID tenant = UUID.randomUUID();
    private final UUID property = UUID.randomUUID();
    private final UUID key = UUID.randomUUID();
    private final BillingInvoiceClient billing = mock(BillingInvoiceClient.class);
    private final OnlinePaymentRepository payments = mock(OnlinePaymentRepository.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PaymentProvider> providers = mock(ObjectProvider.class);
    private final PaymentProvider provider = mock(PaymentProvider.class);
    private final BearerTokenAuthentication tenantActor = actor(tenant, "TENANT");
    private final BillingReservationClient reservations = mock(BillingReservationClient.class);
    private final OnlinePaymentService service = new OnlinePaymentService(billing, payments, providers, Optional.of(reservations));

    static BearerTokenAuthentication actor(UUID id, String role) {
        List<org.springframework.security.core.GrantedAuthority> roles = List.of(new SimpleGrantedAuthority("ROLE_" + role));
        var principal = new DefaultOAuth2AuthenticatedPrincipal(id.toString(), Map.of("sub", id.toString()), roles);
        return new BearerTokenAuthentication(principal,
                new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, "test-placeholder", null, null), roles);
    }

    @ParameterizedTest @ValueSource(strings = {"OWNER", "STAFF", "CUSTOMER"})
    void rejectsOtherRolesBeforeDependencies(String role) {
        rejected(403, () -> service.start(invoice, 100, key, actor(tenant, role)));
        verifyNoInteractions(billing, payments, provider);
    }

    @ParameterizedTest @ValueSource(strings = {"DRAFT", "CANCELLED", "PAID"})
    void rejectsNonPayableInvoices(String status) {
        invoice(tenant, status, 100L);
        rejected(409, () -> service.start(invoice, 100, key, tenantActor));
        verifyNoInteractions(provider);
    }

    @Test void rejectsUnownedIncorrectAmountAndUnavailableBilling() {
        invoice(UUID.randomUUID(), "ISSUED", 100L);
        rejected(403, () -> service.start(invoice, 100, key, tenantActor));
        invoice(tenant, "ISSUED", 100L);
        rejected(400, () -> service.start(invoice, 0, key, tenantActor));
        rejected(409, () -> service.start(invoice, 101, key, tenantActor));
        rejected(409, () -> service.start(invoice, 99, key, tenantActor));
        when(billing.find(invoice, tenantActor)).thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE));
        rejected(503, () -> service.start(invoice, 100, key, tenantActor));
        verify(payments, never()).insert(any(), any(), any(), any(), anyLong(), anyString(), anyString());
        verifyNoInteractions(provider);
    }

    @Test void productionWithoutAdapterDoesNotCreatePendingRecords() {
        invoice(tenant, "OVERDUE", 100L);
        rejected(503, () -> service.start(invoice, 100, key, tenantActor));
        verify(payments, never()).insert(any(), any(), any(), any(), anyLong(), anyString(), anyString());
    }

    @Test void configuredPayOSCannotCreateTenantCheckoutBeforeBillingReservation() {
        invoice(tenant, "OVERDUE", 100L);
        when(providers.getIfUnique()).thenReturn(provider);
        when(provider.supportsTenantCheckout()).thenReturn(false);
        rejected(503, () -> service.start(invoice, 100, key, tenantActor));
        verify(payments, never()).insert(any(), any(), any(), any(), anyLong(), anyString(), anyString());
        verify(provider, never()).createCheckout(any());
    }

    @Test void eligibleAdapterStillRequiresReservationTransport() {
        invoice(tenant, "ISSUED", 100L);
        when(providers.getIfUnique()).thenReturn(provider);
        when(provider.supportsTenantCheckout()).thenReturn(true);
        var blocked = new OnlinePaymentService(billing, payments, providers, Optional.empty());
        rejected(503, () -> blocked.start(invoice, 100, key, tenantActor));
        verify(payments, never()).insert(any(), any(), any(), any(), anyLong(), anyString(), anyString());
        verify(provider, never()).createCheckout(any());
    }

    @Test void retriesPriorTransactionAndRejectsMismatchedPayloadWithoutCallingProvider() {
        var row = new Transaction(UUID.randomUUID(), invoice, 100, "VND", "TEST", "PENDING", null, null, false);
        when(payments.findByKey(tenant, key.toString())).thenReturn(Optional.of(row));
        when(payments.reservationProgress(row.id())).thenReturn(new ReservationProgress(false, null, false));
        assertEquals(row, service.start(invoice, 100, key, tenantActor));
        rejected(409, () -> service.start(invoice, 200, key, tenantActor));
        rejected(409, () -> service.start(UUID.randomUUID(), 100, key, tenantActor));
        verifyNoInteractions(billing, provider);
    }

    @Test void insertsBeforeCheckoutAndStoresHttpsResponse() {
        invoice(tenant, "PARTIALLY_PAID", 100L);
        when(providers.getIfUnique()).thenReturn(provider);
        when(provider.name()).thenReturn("TEST");
        when(provider.supportsTenantCheckout()).thenReturn(true);
        when(provider.createCheckout(any())).thenReturn(new PaymentProvider.Checkout(
                URI.create("https://example.invalid/checkout"), "ref"));
        UUID reservationId = UUID.randomUUID();
        when(payments.findById(eq(tenant), any())).thenAnswer(call ->
                Optional.of(new Transaction(call.getArgument(1), invoice, 100, "VND", "TEST", "PENDING", null, null, false)))
                .thenAnswer(call -> Optional.of(new Transaction(call.getArgument(1), invoice, 100, "VND", "TEST",
                        "PENDING", "https://example.invalid/checkout", null, false)));
        when(payments.reservationProgress(any())).thenReturn(new ReservationProgress(true, null, false),
                new ReservationProgress(true, reservationId, false));
        when(payments.claimProviderCreate(any(), eq(reservationId))).thenReturn(true);
        when(reservations.reserve(any())).thenAnswer(call -> new BillingReservationClient.Reservation(
                reservationId, call.getArgument(0), BillingReservationClient.Status.RESERVED, null));
        when(reservations.prepareCheckout(any(), eq(reservationId))).thenAnswer(call -> new BillingReservationClient.Reservation(
                reservationId, new BillingReservationClient.Request(invoice, call.getArgument(0), tenant, 100, "VND"),
                BillingReservationClient.Status.CHECKOUT_STARTED, null));
        var created = service.start(invoice, 100, key, tenantActor);
        var order = inOrder(payments, reservations, provider);
        order.verify(payments).insert(created.id(), invoice, tenant, property, 100, "TEST", key.toString());
        order.verify(reservations).reserve(new BillingReservationClient.Request(invoice, created.id(), tenant, 100, "VND"));
        order.verify(payments).linkReservation(created.id(), reservationId);
        order.verify(reservations).prepareCheckout(created.id(), reservationId);
        order.verify(payments).claimProviderCreate(created.id(), reservationId);
        order.verify(provider).createCheckout(new PaymentProvider.CheckoutRequest(created.id(), invoice, 100, "VND"));
        order.verify(payments).storeCheckout(created.id(), created.checkoutUrl(), "ref");
        assertFalse(created.billingApplied());
    }

    private void invoice(UUID owner, String status, long balance) {
        when(billing.find(invoice, tenantActor)).thenReturn(new BillingInvoiceClient.Invoice(invoice, owner, property, status, balance));
    }

    private void rejected(int code, Runnable action) {
        assertEquals(code, assertThrows(ResponseStatusException.class, action::run).getStatusCode().value());
    }
}
