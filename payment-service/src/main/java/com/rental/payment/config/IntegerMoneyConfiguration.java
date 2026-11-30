package com.rental.payment.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import tools.jackson.databind.DeserializationFeature;

/** Reject fractional JSON values for integer VND and meter fields instead of truncating them. */
@Configuration
public class IntegerMoneyConfiguration {
    @Bean
    public JsonMapperBuilderCustomizer integerMoneyCustomizer() {
        return builder -> builder.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }
}
