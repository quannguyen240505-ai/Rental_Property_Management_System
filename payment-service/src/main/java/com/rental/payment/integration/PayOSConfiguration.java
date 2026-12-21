package com.rental.payment.integration;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

@Configuration(proxyBeanMethods = false)
@Conditional(PayOSConfiguration.Enabled.class)
class PayOSConfiguration {
    @Bean
    PayOSPaymentProvider payOSPaymentProvider(PayOSCheckoutStore store, Environment env) {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        return new PayOSPaymentProvider(store, http, providerBaseUri(env),
                env.getRequiredProperty("PAYOS_CLIENT_ID"), env.getRequiredProperty("PAYOS_API_KEY"),
                env.getRequiredProperty("PAYOS_CHECKSUM_KEY"), env.getRequiredProperty("PAYOS_RETURN_URL"),
                env.getRequiredProperty("PAYOS_CANCEL_URL"), Duration.ofSeconds(8),
                tenantCheckoutEnabled(env));
    }

    static boolean tenantCheckoutEnabled(Environment env) {
        if (!"true".equalsIgnoreCase(
                env.getProperty("PAYOS_TENANT_CHECKOUT_ENABLED", "false"))) {
            return false;
        }

        for (String key : new String[]{
                "PAYOS_ENABLED",
                "PAYOS_WEBHOOK_ENABLED",
                "PAYOS_RECONCILIATION_ENABLED",
                "PAYMENT_BILLING_OUTBOX_ENABLED"}) {
            if (!"true".equalsIgnoreCase(env.getProperty(key))) {
                throw new IllegalStateException(
                        "Tenant checkout requires " + key);
            }
        }

        for (String key : new String[]{
                "WORKLOAD_PAYMENT_TOKEN_URL",
                "WORKLOAD_PAYMENT_CHECKOUT_CLIENT_SECRET",
                "WORKLOAD_PAYMENT_RECONCILIATION_CLIENT_SECRET",
                "WORKLOAD_PAYMENT_OUTBOX_CLIENT_SECRET"}) {
            String value = env.getProperty(key);
            if (value == null || value.isBlank()) {
                throw new IllegalStateException(
                        "Tenant checkout requires " + key);
            }
        }

        return true;
    }

    static URI providerBaseUri(Environment env) {
        if (!env.matchesProfiles("test")) {
            return URI.create("https://api-merchant.payos.vn");
        }

        // Require a local mock in test so a missing override cannot contact PayOS.
        String mockUrl = env.getRequiredProperty("PAYOS_TEST_BASE_URL");
        if (!mockUrl.matches("http://(127\\.0\\.0\\.1|\\[::1\\]):[0-9]{1,5}/?")) {
            throw new IllegalArgumentException("PAYOS_TEST_BASE_URL must be a loopback HTTP origin with a port");
        }
        URI mockUri = URI.create(mockUrl);
        if (mockUri.getPort() < 1 || mockUri.getPort() > 65535) {
            throw new IllegalArgumentException("PAYOS_TEST_BASE_URL port must be between 1 and 65535");
        }
        return mockUri;
    }

    static class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var env = context.getEnvironment();
            if (!"true".equalsIgnoreCase(env.getProperty("PAYOS_ENABLED"))) {
                return false;
            }
            for (String key : new String[]{"PAYOS_CLIENT_ID", "PAYOS_API_KEY", "PAYOS_CHECKSUM_KEY"}) {
                var value = env.getProperty(key);
                if (value == null || value.isBlank() || !value.matches("[!-~]+")) {
                    return false;
                }
            }
            return PayOSPaymentProvider.httpsUrl(env.getProperty("PAYOS_RETURN_URL"))
                    && PayOSPaymentProvider.httpsUrl(env.getProperty("PAYOS_CANCEL_URL"));
        }
    }
}
