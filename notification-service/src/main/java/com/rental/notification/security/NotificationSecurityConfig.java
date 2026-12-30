package com.rental.notification.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
public class NotificationSecurityConfig {
	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http, NotificationAuthFilter filter) throws Exception {
		return http.csrf(AbstractHttpConfigurer::disable).httpBasic(AbstractHttpConfigurer::disable)
				.formLogin(AbstractHttpConfigurer::disable)
				.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(a -> a.requestMatchers("/actuator/health", "/actuator/info").permitAll()
						.requestMatchers(HttpMethod.GET, "/api/notifications/me").authenticated()
						.requestMatchers(HttpMethod.PATCH, "/api/notifications/*/read", "/api/notifications/me/read-all").authenticated().anyRequest()
						.denyAll())
				.addFilterBefore(filter, UsernamePasswordAuthenticationFilter.class).build();
	}
}
