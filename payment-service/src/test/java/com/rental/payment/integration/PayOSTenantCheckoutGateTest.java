package com.rental.payment.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class PayOSTenantCheckoutGateTest {

    private MockEnvironment validEnvironment() {
        return new MockEnvironment()
                .withProperty("PAYOS_TENANT_CHECKOUT_ENABLED", "true")
                .withProperty("PAYOS_ENABLED", "true")
                .withProperty("PAYOS_WEBHOOK_ENABLED", "true")
                .withProperty("PAYOS_RECONCILIATION_ENABLED", "true")
                .withProperty("PAYMENT_BILLING_OUTBOX_ENABLED", "true")
                .withProperty("WORKLOAD_PAYMENT_TOKEN_URL",
                        "http://localhost:18081/internal/workload/token")
                .withProperty("WORKLOAD_PAYMENT_CHECKOUT_CLIENT_SECRET",
                        "synthetic-checkout-secret")
                .withProperty("WORKLOAD_PAYMENT_RECONCILIATION_CLIENT_SECRET",
                        "synthetic-reconciliation-secret")
                .withProperty("WORKLOAD_PAYMENT_OUTBOX_CLIENT_SECRET",
                        "synthetic-outbox-secret");
    }

    @Test
    void disabledByDefault() {
        assertFalse(PayOSConfiguration.tenantCheckoutEnabled(
                new MockEnvironment()));
    }

    @Test
    void explicitFalseRemainsDisabled() {
        var env = validEnvironment()
                .withProperty("PAYOS_TENANT_CHECKOUT_ENABLED", "false");

        assertFalse(PayOSConfiguration.tenantCheckoutEnabled(env));
    }

    @Test
    void invalidFlagRemainsDisabled() {
        var env = validEnvironment()
                .withProperty("PAYOS_TENANT_CHECKOUT_ENABLED", "invalid");

        assertFalse(PayOSConfiguration.tenantCheckoutEnabled(env));
    }

    @Test
    void completeLocalConfigurationEnablesGate() {
        assertTrue(PayOSConfiguration.tenantCheckoutEnabled(
                validEnvironment()));
    }

    @Test
    void everyRequiredSwitchMustBeEnabled() {
        for (String key : new String[]{
                "PAYOS_ENABLED",
                "PAYOS_WEBHOOK_ENABLED",
                "PAYOS_RECONCILIATION_ENABLED",
                "PAYMENT_BILLING_OUTBOX_ENABLED"}) {

            var env = validEnvironment()
                    .withProperty(key, "false");

            var error = assertThrows(IllegalStateException.class,
                    () -> PayOSConfiguration.tenantCheckoutEnabled(env));

            assertTrue(error.getMessage().contains(key));
        }
    }

    @Test
    void everyRequiredWorkloadSettingMustBePresent() {
        for (String key : new String[]{
                "WORKLOAD_PAYMENT_TOKEN_URL",
                "WORKLOAD_PAYMENT_CHECKOUT_CLIENT_SECRET",
                "WORKLOAD_PAYMENT_RECONCILIATION_CLIENT_SECRET",
                "WORKLOAD_PAYMENT_OUTBOX_CLIENT_SECRET"}) {

            var env = validEnvironment()
                    .withProperty(key, "");

            var error = assertThrows(IllegalStateException.class,
                    () -> PayOSConfiguration.tenantCheckoutEnabled(env));

            assertTrue(error.getMessage().contains(key));
        }
    }

    @Test
    void legacyConstructorRemainsDisabled() {
        var provider = new PayOSPaymentProvider(
                mock(PayOSCheckoutStore.class),
                HttpClient.newHttpClient(),
                URI.create("http://127.0.0.1:9999"),
                "synthetic-client",
                "synthetic-api-key",
                "synthetic-checksum-key",
                "https://example.invalid/return",
                "https://example.invalid/cancel",
                Duration.ofSeconds(1));

        assertFalse(provider.supportsTenantCheckout());
    }

    @Test
    void explicitConstructorHonorsGate() {
        for (boolean enabled : new boolean[]{false, true}) {
            var provider = new PayOSPaymentProvider(
                    mock(PayOSCheckoutStore.class),
                    HttpClient.newHttpClient(),
                    URI.create("http://127.0.0.1:9999"),
                    "synthetic-client",
                    "synthetic-api-key",
                    "synthetic-checksum-key",
                    "https://example.invalid/return",
                    "https://example.invalid/cancel",
                    Duration.ofSeconds(1),
                    enabled);

            assertEquals(enabled, provider.supportsTenantCheckout());
        }
    }
}