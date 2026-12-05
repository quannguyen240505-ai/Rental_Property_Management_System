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
        return new PayOSPaymentProvider(store, http, URI.create("https://api-merchant.payos.vn"),
                env.getRequiredProperty("PAYOS_CLIENT_ID"), env.getRequiredProperty("PAYOS_API_KEY"),
                env.getRequiredProperty("PAYOS_CHECKSUM_KEY"), env.getRequiredProperty("PAYOS_RETURN_URL"),
                env.getRequiredProperty("PAYOS_CANCEL_URL"), Duration.ofSeconds(8));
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
