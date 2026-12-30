package com.rental.property.notification;

import com.rental.property.integration.PropertyWorkloadHttp;
import com.rental.property.integration.PropertyWorkloadTokenClient;
import java.time.Clock;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import com.rental.property.integration.PropertyWorkloadTokenClient.Client;

/** Transport only: no recipient claim, scheduler, or RabbitMQ publication is started here. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "property.notification.recipients", name = "enabled", havingValue = "true")
class PropertyRecipientLookupConfiguration {
    @Bean PropertyWorkloadHttp propertyRecipientHttp() { return new PropertyWorkloadHttp(); }
    @Bean PropertyWorkloadTokenClient propertyWorkloadTokenClient(Environment env, PropertyWorkloadHttp http) {
        return new PropertyWorkloadTokenClient(env.getRequiredProperty("property.notification.recipients.auth-base-url"),
                Map.of(Client.OWNER, env.getRequiredProperty("WORKLOAD_PROPERTY_OWNER_LOOKUP_CLIENT_SECRET"),
                       Client.RENTAL, env.getRequiredProperty("WORKLOAD_PROPERTY_RENTAL_LOOKUP_CLIENT_SECRET")),
                http, Clock.systemUTC());
    }
    @Bean PropertyRecipientLookup propertyRecipientLookup(Environment env, PropertyWorkloadTokenClient tokens,
                                                           PropertyWorkloadHttp http) {
        return new PropertyRecipientLookup(env.getRequiredProperty("property.notification.recipients.auth-base-url"),
                env.getRequiredProperty("property.notification.recipients.rental-base-url"), tokens, http);
    }
}
