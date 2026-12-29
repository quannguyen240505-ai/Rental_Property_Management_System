package com.rental.property.notification;

import com.rental.property.integration.PropertyWorkloadTokenClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;

class PropertyRecipientLookupConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertyRecipientLookupConfiguration.class);
    @Test void disabledByDefault() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(PropertyRecipientLookup.class);
            assertThat(context).doesNotHaveBean(PropertyWorkloadTokenClient.class);
        });
    }
    @Test void enabledRequiresCredentialsAndUrls() {
        runner.withPropertyValues("property.notification.recipients.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }
    @Test void enabledCreatesOnlyLookupTransport() {
        runner.withPropertyValues("property.notification.recipients.enabled=true",
                "property.notification.recipients.auth-base-url=http://127.0.0.1:18081",
                "property.notification.recipients.rental-base-url=http://127.0.0.1:18084",
                "WORKLOAD_PROPERTY_OWNER_LOOKUP_CLIENT_SECRET=qa-owner-only",
                "WORKLOAD_PROPERTY_RENTAL_LOOKUP_CLIENT_SECRET=qa-rental-only")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(PropertyRecipientLookup.class);
                    assertThat(context).hasSingleBean(PropertyWorkloadTokenClient.class);
                    assertThat(context).doesNotHaveBean(PricingDispatchJob.class);
                    assertThat(context).doesNotHaveBean("org.springframework.context.annotation.internalScheduledAnnotationProcessor");
                });
    }
}
