package com.rental.rental.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RentalMySqlTestDataSourceTest {
    private static final String QA_URL = "jdbc:mysql://127.0.0.1:3307/rental_test";
    private static final String CI_URL = "jdbc:mysql://localhost:3306/rental_test";
    private static final Map<String, String> GITHUB_JOB = Map.of(
            "CI", "true", "GITHUB_ACTIONS", "true", "RUNNER_ENVIRONMENT", "github-hosted",
            "RUNNER_OS", "Linux", "GITHUB_JOB", "rental-mysql-it", "GITHUB_WORKFLOW", "Backend CI");

    @Test
    void acceptsIsolatedQaConfiguration() {
        var settings = RentalMySqlTestDataSource.validate(properties(QA_URL), Map.of(), "Windows 11");
        assertEquals(QA_URL, settings.url());
        assertEquals(3307, settings.port());
    }

    @Test
    void acceptsCiConfigurationAndPinsNumericLoopback() {
        var settings = RentalMySqlTestDataSource.validate(properties(CI_URL), GITHUB_JOB, "Linux");
        assertEquals("jdbc:mysql://127.0.0.1:3306/rental_test", settings.url());
        assertEquals(3306, settings.port());
    }

    @ParameterizedTest
    @ValueSource(strings = {CI_URL, "jdbc:mysql://127.0.0.1:3306/rental_test",
            "jdbc:mysql://127.0.0.1:3307/rental_rental_db", "jdbc:mysql://mysql:3307/rental_test",
            "jdbc:mysql://127.0.0.1:3307/rental_test?createDatabaseIfNotExist=true",
            "jdbc:mysql://127.0.0.1:3307,other:3307/rental_test", ""})
    void rejectsUnsafeLocalUrlBeforeRegisteringDataSource(String url) {
        try (var context = new GenericApplicationContext()) {
            context.setEnvironment(properties(url));
            assertThrows(IllegalStateException.class,
                    () -> new RentalMySqlTestDataSource().initialize(context, Map.of(), "Windows 11"));
            assertFalse(context.containsBeanDefinition("dataSource"));
        }
    }

    @Test
    void rejectsCiFlagsWithoutTheExpectedHostedJob() {
        assertThrows(IllegalStateException.class, () -> RentalMySqlTestDataSource.validate(
                properties(CI_URL), Map.of("CI", "true", "GITHUB_ACTIONS", "true"), "Linux"));
        assertThrows(IllegalStateException.class, () -> RentalMySqlTestDataSource.validate(
                properties(CI_URL), GITHUB_JOB, "Windows 11"));
    }

    @ParameterizedTest
    @ValueSource(strings = {QA_URL, "jdbc:mysql://127.0.0.1:3306/rental_rental_db",
            "jdbc:mysql://mysql:3306/rental_test"})
    void rejectsWrongCiDatasource(String url) {
        assertThrows(IllegalStateException.class, () -> RentalMySqlTestDataSource.validate(
                properties(url), GITHUB_JOB, "Linux"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring.flyway.url", "spring.flyway.user", "spring.flyway.password",
            "spring.flyway.schemas[0]", "spring.flyway.default-schema", "spring.datasource.jndi-name"})
    void rejectsIndependentDatasourceOrSchemaOverrides(String property) {
        assertThrows(IllegalStateException.class, () -> RentalMySqlTestDataSource.validate(
                properties(QA_URL).withProperty(property, "override"), Map.of(), "Windows 11"));
    }

    @Test
    void rejectsUnexpectedAccountAndMissingCredentials() {
        assertThrows(IllegalStateException.class, () -> RentalMySqlTestDataSource.validate(
                properties(QA_URL).withProperty("spring.datasource.username", "root"), Map.of(), "Windows 11"));
        assertThrows(IllegalStateException.class, () -> RentalMySqlTestDataSource.validate(
                properties(QA_URL).withProperty("spring.datasource.password", ""), Map.of(), "Windows 11"));
    }

    @ParameterizedTest
    @ValueSource(ints = {3307, 3306})
    void returnsOnlyVerifiedConnections(int port) throws SQLException {
        var fixture = new ConnectionFixture("rental_test", port, "rental_tester");
        assertSame(fixture.connection, fixture.guard(port).getConnection());
        verify(fixture.connection, never()).close();
    }

    @Test
    void closesConnectionsWithUnexpectedSchemaPortOrAccount() throws SQLException {
        for (var fixture : new ConnectionFixture[]{
                new ConnectionFixture("rental_rental_db", 3307, "rental_tester"),
                new ConnectionFixture("rental_test", 3306, "rental_tester"),
                new ConnectionFixture("rental_test", 3307, "root")}) {
            assertThrows(SQLException.class, () -> fixture.guard(3307).getConnection());
            verify(fixture.connection).close();
        }
    }

    private static MockEnvironment properties(String url) {
        return new MockEnvironment().withProperty("spring.datasource.url", url)
                .withProperty("spring.datasource.username", "rental_tester")
                .withProperty("spring.datasource.password", "test-password");
    }

    private static final class ConnectionFixture {
        private final DataSource delegate = mock(DataSource.class);
        private final Connection connection = mock(Connection.class);

        ConnectionFixture(String schema, int port, String account) throws SQLException {
            Statement statement = mock(Statement.class);
            ResultSet result = mock(ResultSet.class);
            when(delegate.getConnection()).thenReturn(connection);
            when(connection.createStatement()).thenReturn(statement);
            when(statement.executeQuery("SELECT DATABASE(), @@port, SUBSTRING_INDEX(CURRENT_USER(), '@', 1)"))
                    .thenReturn(result);
            when(result.next()).thenReturn(true);
            when(result.getString(1)).thenReturn(schema);
            when(result.getInt(2)).thenReturn(port);
            when(result.getString(3)).thenReturn(account);
        }

        DataSource guard(int expectedPort) {
            return new RentalMySqlTestDataSource.GuardedDataSource(delegate, expectedPort);
        }
    }
}
