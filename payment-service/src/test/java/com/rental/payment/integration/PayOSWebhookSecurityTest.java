package com.rental.payment.integration;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import com.rental.payment.config.SecurityConfig;
import com.rental.payment.controller.PayOSWebhookController;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

class PayOSWebhookSecurityTest {
    @Test
    void disabledRouteIsDeniedByDefault() throws Exception {
        try (var ctx = context(false)) {
            mvc(ctx).perform(post(PayOSWebhookController.PATH).contentType("application/json").content("{}"))
                    .andExpect(status().isUnauthorized());
            verifyNoInteractions(ctx.getBean(PayOSReconciliationService.class));
        }
    }

    @Test
    void enabledWebhookUsesSignaturePathWithoutUserBearerAndOtherRoutesStillRequireAuth() throws Exception {
        try (var ctx = context(true)) {
            var mvc = mvc(ctx);
            mvc.perform(post(PayOSWebhookController.PATH).contentType("application/json").content("{}"))
                    .andExpect(status().isNoContent());
            mvc.perform(post(PayOSWebhookController.PATH).contentType("application/json").content("{}")
                            .header("Authorization", "Bearer deliberate-invalid-user-fixture"))
                    .andExpect(status().isNoContent());
            mvc.perform(get(PayOSWebhookController.PATH)).andExpect(status().isUnauthorized());
            mvc.perform(post("/api/payments/transactions").contentType("application/json").content("{}"))
                    .andExpect(status().isUnauthorized());
            verify(ctx.getBean(PayOSReconciliationService.class), times(2))
                    .receive(eq(ctx.getBean(PayOSPaymentProvider.class)), any(byte[].class));
        }
    }

    private AnnotationConfigWebApplicationContext context(boolean enabled) {
        var ctx = new AnnotationConfigWebApplicationContext();
        ctx.setServletContext(new MockServletContext());
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("webhook-test", Map.of(
                "PAYOS_WEBHOOK_ENABLED", Boolean.toString(enabled),
                "auth.base-url", "http://127.0.0.1:1",
                "auth.service-key", "test-only-internal-service-key-1234567890")));
        ctx.register(TestBeans.class);
        ctx.refresh();
        return ctx;
    }

    private org.springframework.test.web.servlet.MockMvc mvc(AnnotationConfigWebApplicationContext ctx) {
        return MockMvcBuilders.webAppContextSetup(ctx).addFilters(ctx.getBean(FilterChainProxy.class)).build();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebMvc
    @EnableWebSecurity
    @Import({SecurityConfig.class, PayOSWebhookController.class})
    static class TestBeans {
        @Bean PayOSPaymentProvider testProvider() { return mock(PayOSPaymentProvider.class); }
        @Bean PayOSReconciliationService testReconciliation() { return mock(PayOSReconciliationService.class); }
    }
}
