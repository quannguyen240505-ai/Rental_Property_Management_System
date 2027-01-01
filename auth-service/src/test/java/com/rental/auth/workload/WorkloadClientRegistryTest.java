package com.rental.auth.workload;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

class WorkloadClientRegistryTest {
	private static final String CLIENT = "payment-checkout";
	private static final String AUDIENCE = "billing-service";
	private static final String SECRET = "test-only-checkout-credential";
	private static final String READ = "billing.reservations.read";
	private static final String PREPARE = "billing.reservations.prepare";
	private static WorkloadClientRegistry registry;

	@BeforeAll
	static void registerClients() {
		String hash = new BCryptPasswordEncoder(12).encode(SECRET);
		registry = new WorkloadClientRegistry(
				Map.of(CLIENT, new WorkloadProperties.Client(true, hash, AUDIENCE, Set.of(READ, PREPARE)),
						"disabled-client", new WorkloadProperties.Client(false, hash, AUDIENCE, Set.of(READ))));
	}

	@Test
	void grantsOnlyRequestedScopesInRequestOrder() {
		assertThat(registry.authorize(CLIENT, SECRET, null, READ))
				.isEqualTo(new WorkloadClientRegistry.Grant(CLIENT, AUDIENCE, READ));
		assertThat(registry.authorize(CLIENT, SECRET, AUDIENCE, PREPARE + " " + READ + " " + PREPARE).scope())
				.isEqualTo(PREPARE + " " + READ);
	}

	@ParameterizedTest
	@ValueSource(strings = { "unknown-client", "disabled-client" })
	void unknownAndDisabledClientsReturnTheSameError(String client) {
		assertError("invalid_client", client, SECRET, AUDIENCE, READ);
	}

	@Test
	void rejectsWrongAndOverlongSecrets() {
		assertError("invalid_client", CLIENT, "wrong-test-credential", null, READ);
		assertError("invalid_client", CLIENT, "x".repeat(73), null, READ);
	}

	@ParameterizedTest
	@NullAndEmptySource
	@ValueSource(strings = { "*", "billing.*", "billing.ledger.apply", "billing.reservations.read ",
			"billing.reservations.read\tbilling.reservations.prepare", " billing.reservations.read" })
	void rejectsMissingMalformedOrUnregisteredScopes(String scope) {
		assertError("invalid_scope", CLIENT, SECRET, null, scope);
	}

	@Test
	void rejectsAudienceOutsideTheRegistration() {
		assertError("invalid_request", CLIENT, SECRET, "another-service", READ);
	}

	@Test
	void keepsAllShippedClientsDisabledWithoutEnvironmentOverrides() throws IOException {
		var environment = new MockEnvironment();

		var defaults = new YamlPropertySourceLoader().load("auth defaults", new ClassPathResource("application.yml"));

		defaults.forEach(environment.getPropertySources()::addLast);

		var clients = Binder.get(environment).bind("app.workload", WorkloadProperties.class).get().clients();

		assertThat(clients).containsOnlyKeys("auth-rental-role-verifier", "payment-checkout", "payment-reconciliation", "payment-outbox",
				"property-rental-lookup", "rental-property-lookup", "property-owner-lookup", "billing-owner-lookup",
				"gateway-introspection", "billing-introspection", "payment-introspection", "property-introspection",
				"rental-introspection", "notification-introspection", "billing-settlement-rental",
				"billing-settlement-payment", "rental-billing-settlement", "rental-payment-settlement",
				"rental-property-lifecycle", "rental-property-pricing", "property-payment-hold-approval",
                "property-ai-room-search", "ai-property-room-sync");

		assertThat(clients.values()).allSatisfy(client -> {
			assertThat(client.enabled()).isFalse();
			assertThat(client.secretHash()).isEmpty();
		});

		assertThat(clients.get("auth-rental-role-verifier").audience()).isEqualTo("rental-service");
		assertThat(clients.get("auth-rental-role-verifier").scopes()).containsExactly("rental.tenant-role.verify");
		assertThat(clients.entrySet()).filteredOn(e -> !e.getKey().equals("auth-rental-role-verifier"))
				.allSatisfy(e -> assertThat(e.getValue().scopes()).doesNotContain("rental.tenant-role.verify"));

        assertThat(clients.get("property-ai-room-search").audience()).isEqualTo("ai-service");
        assertThat(clients.get("property-ai-room-search").scopes()).containsExactly("ai.rooms.search");
        assertThat(clients.get("ai-property-room-sync").audience()).isEqualTo("property-service");
        assertThat(clients.get("ai-property-room-sync").scopes()).containsExactly("property.rooms.search-snapshot.read");
        assertThat(clients.entrySet()).filteredOn(e -> !e.getKey().equals("property-ai-room-search"))
                .allSatisfy(e -> assertThat(e.getValue().scopes()).doesNotContain("ai.rooms.search"));
        assertThat(clients.entrySet()).filteredOn(e -> !e.getKey().equals("ai-property-room-sync"))
                .allSatisfy(e -> assertThat(e.getValue().scopes()).doesNotContain("property.rooms.search-snapshot.read"));

		var holdApproval = clients.get("property-payment-hold-approval");
		assertThat(holdApproval.audience()).isEqualTo("payment-service");
		assertThat(holdApproval.scopes()).containsExactly("payment.room-hold-deposits.read");
		assertThat(clients.entrySet()).filteredOn(e -> !e.getKey().equals("property-payment-hold-approval"))
				.allSatisfy(e -> assertThat(e.getValue().scopes()).doesNotContain("payment.room-hold-deposits.read"));

		// Kiem tra audience va scope cua cac client Settlement.
		assertThat(clients.get("billing-settlement-rental").audience()).isEqualTo("rental-service");

		assertThat(clients.get("billing-settlement-rental").scopes()).containsExactlyInAnyOrder(
				"rental.settlement.read", "rental.settlement.complete", "rental.settlement.allocate");

		assertThat(clients.get("billing-settlement-payment").audience()).isEqualTo("payment-service");

		assertThat(clients.get("billing-settlement-payment").scopes()).containsExactlyInAnyOrder(
				"payment.deposits.read", "payment.refunds.read", "payment.settlements.plan.write",
				"payment.settlements.cancel");

		assertThat(clients.get("rental-billing-settlement").audience()).isEqualTo("billing-service");

		assertThat(clients.get("rental-billing-settlement").scopes()).containsExactly("billing.settlements.read");

		assertThat(clients.get("rental-payment-settlement").audience()).isEqualTo("payment-service");

		assertThat(clients.get("rental-payment-settlement").scopes()).containsExactly("payment.settlements.read");

		assertThat(clients.get("rental-property-lookup").audience()).isEqualTo("property-service");
		assertThat(clients.get("rental-property-lookup").scopes()).containsExactlyInAnyOrder("property.rooms.read", "property.occupancy-history.read");
		assertThat(clients.entrySet()).filteredOn(e -> !e.getKey().equals("rental-property-lookup")).allSatisfy(e ->
				assertThat(e.getValue().scopes()).doesNotContain("property.occupancy-history.read"));
		assertThat(clients.get("rental-property-lookup").scopes()).doesNotContain(
				"property.rooms.write", "property.pricing.read");

		assertThat(clients.get("rental-property-lifecycle").audience()).isEqualTo("property-service");

		assertThat(clients.get("rental-property-lifecycle").scopes()).containsExactly("property.rooms.write");
		assertThat(clients.get("rental-property-pricing").audience()).isEqualTo("property-service");

		assertThat(clients.get("rental-property-pricing").scopes()).containsExactly("property.pricing.read");
	}


	@Test
	void existingEnabledLookupCanRequestRegisteredHistoryScope() throws IOException {
		String secret = "test-only-existing-room-lookup";
		var environment = new MockEnvironment();
		new YamlPropertySourceLoader().load("auth defaults", new ClassPathResource("application.yml"))
				.forEach(environment.getPropertySources()::addLast);
		var client = Binder.get(environment).bind("app.workload", WorkloadProperties.class).get()
				.clients().get("rental-property-lookup");
		var enabled = new WorkloadClientRegistry(Map.of("rental-property-lookup",
				new WorkloadProperties.Client(true, new BCryptPasswordEncoder(12).encode(secret),
						client.audience(), client.scopes())));
		assertThat(enabled.authorize("rental-property-lookup", secret, "property-service",
				"property.rooms.read").scope()).isEqualTo("property.rooms.read");
		assertThat(enabled.authorize("rental-property-lookup", secret, "property-service",
				"property.occupancy-history.read").scope()).isEqualTo("property.occupancy-history.read");
	}

	@Test
	void registeredOccupancyHistoryScopeIsLimitedToTheRentalPropertyLookupClient() {
		String secret = "test-only-rental-property-lookup";
		String hash = new BCryptPasswordEncoder(12).encode(secret);
		var scoped = new WorkloadClientRegistry(Map.of(
				"rental-property-lookup", new WorkloadProperties.Client(true, hash,
						"property-service", Set.of("property.rooms.read", "property.occupancy-history.read")),
				"rental-property-lifecycle", new WorkloadProperties.Client(true, hash,
						"property-service", Set.of("property.rooms.write"))));
		assertThat(scoped.authorize("rental-property-lookup", secret, "property-service",
				"property.occupancy-history.read").scope()).isEqualTo("property.occupancy-history.read");
		assertThat(scoped.authorize("rental-property-lookup", secret, "property-service",
				"property.rooms.read property.occupancy-history.read").scope())
				.isEqualTo("property.rooms.read property.occupancy-history.read");
		assertThatThrownBy(() -> scoped.authorize("rental-property-lookup", secret,
				"property-service", "property.rooms.write"))
				.isInstanceOf(OAuth2AuthenticationException.class)
				.satisfies(error -> assertThat(((OAuth2AuthenticationException) error).getError().getErrorCode())
						.isEqualTo("invalid_scope"));
		assertThatThrownBy(() -> scoped.authorize("rental-property-lifecycle", secret,
				"property-service", "property.occupancy-history.read"))
				.isInstanceOf(OAuth2AuthenticationException.class)
				.satisfies(error -> assertThat(((OAuth2AuthenticationException) error).getError().getErrorCode())
						.isEqualTo("invalid_scope"));
		assertThatThrownBy(() -> scoped.authorize("rental-property-lookup", secret,
				"rental-service", "property.occupancy-history.read"))
				.isInstanceOf(OAuth2AuthenticationException.class)
				.satisfies(error -> assertThat(((OAuth2AuthenticationException) error).getError().getErrorCode())
						.isEqualTo("invalid_request"));
	}

	@Test
	void rejectsPlaintextConfigurationAndWildcardRegistration() {
		var plaintext = new WorkloadProperties.Client(true, SECRET, AUDIENCE, Set.of(READ));
		assertThatThrownBy(() -> new WorkloadClientRegistry(Map.of(CLIENT, plaintext)))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("BCrypt")
				.hasMessageNotContaining(SECRET);
		var wildcard = new WorkloadProperties.Client(false, "", AUDIENCE, Set.of("billing.*"));
		assertThatThrownBy(() -> new WorkloadClientRegistry(Map.of(CLIENT, wildcard)))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("registration");
	}

	private static void assertError(String code, String client, String secret, String audience, String scope) {
		var error = assertThrows(OAuth2AuthenticationException.class,
				() -> registry.authorize(client, secret, audience, scope));
		assertThat(error.getError().getErrorCode()).isEqualTo(code);
	}
}
