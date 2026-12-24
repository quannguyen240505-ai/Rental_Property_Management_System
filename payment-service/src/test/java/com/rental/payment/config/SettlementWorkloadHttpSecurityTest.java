package com.rental.payment.config;

import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SettlementWorkloadHttpSecurityTest {

    private static final String PATH =
            "/internal/settlements/11111111-1111-4111-8111-111111111111/payment-verification";

    private AnnotationConfigWebApplicationContext context;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());

        context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("payment-workload-test", Map.of(
                        "payment.workload.internal-enabled", true,
                        "payment.workload.issuer", "https://workload.test.invalid",
                        "payment.workload.jwks-url",
                        "http://127.0.0.1:1/oauth2/jwks"
                ))
        );

        context.register(TestConfig.class);
        context.refresh();

        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean(FilterChainProxy.class))
                .build();
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void missingBearerReturns401() throws Exception {
        mvc.perform(get(PATH))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("WWW-Authenticate"));
    }

    @Test
    void invalidBearerReturns401() throws Exception {
        mvc.perform(get(PATH)
                        .header("Authorization", "Bearer invalid-token"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().exists("WWW-Authenticate"));
    }

    @Test
    void forgedInternalHeadersCannotReplaceWorkloadToken() throws Exception {
        mvc.perform(get(PATH)
                        .header("X-Service-Key", "fake-service-key")
                        .header("X-User-Role", "OWNER")
                        .header("X-User-Id",
                                "22222222-2222-4222-8222-222222222222"))
                .andExpect(status().isUnauthorized());
    }

    @Configuration
    @EnableWebSecurity
    @EnableWebMvc
    @Import(SettlementWorkloadSecurityConfig.class)
    static class TestConfig {}
}