package com.rental.rental.service;

import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.Map;

public final class RentalMySqlTestDataSource implements ApplicationContextInitializer<GenericApplicationContext> {
    private static final String SCHEMA = "rental_test";
    private static final String USER = "rental_tester";
    private static final String MYSQL_URL = "jdbc:mysql://";
    private static final String QA_OPTIONS = "?useSSL=false&allowPublicKeyRetrieval=true";
    private static final List<String> OVERRIDES = List.of(
            "spring.datasource.jndi-name", "spring.datasource.type",
            "spring.flyway.url", "spring.flyway.user", "spring.flyway.password",
            "spring.flyway.driver-class-name", "spring.flyway.default-schema", "spring.flyway.schemas",
            "spring.flyway.init-sqls");

    @Override
    public void initialize(GenericApplicationContext context) {
        initialize(context, System.getenv(), System.getProperty("os.name"));
    }

    void initialize(GenericApplicationContext context, Map<String, String> variables, String osName) {
        Settings settings = validate(context.getEnvironment(), variables, osName);
        // Register before auto-configuration so Flyway and JPA both use the checked connection.
        context.registerBean("dataSource", DataSource.class, () -> new GuardedDataSource(
                new DriverManagerDataSource(settings.url(), USER, settings.password()), settings.port()));
    }

    static Settings validate(Environment properties, Map<String, String> variables, String osName) {
        Binder binder = Binder.get(properties);
        for (String override : OVERRIDES) {
            if (binder.bind(override, String[].class).isBound()) {
                throw new IllegalStateException("Rental MySQL guard disallows " + override);
            }
        }

        boolean ci = "true".equals(variables.get("GITHUB_ACTIONS"));
        if (ci && !("true".equals(variables.get("CI"))
                && "github-hosted".equals(variables.get("RUNNER_ENVIRONMENT"))
                && "Linux".equals(variables.get("RUNNER_OS")) && "Linux".equals(osName)
                && "rental-mysql-it".equals(variables.get("GITHUB_JOB"))
                && "Backend CI".equals(variables.get("GITHUB_WORKFLOW")))) {
            throw new IllegalStateException("Rental MySQL guard requires the GitHub-hosted Rental MySQL job");
        }

        int port = ci ? 3306 : 3307;
        String endpoint = MYSQL_URL + "127.0.0.1:" + port + "/" + SCHEMA;
        String configuredUrl = property(binder, "spring.datasource.url");
        String driver = binder.bind("spring.datasource.driver-class-name", String.class)
                .orElse("com.mysql.cj.jdbc.Driver");
        String password = property(binder, "spring.datasource.password");
        if (!(endpoint.equals(configuredUrl)
                || (ci && (MYSQL_URL + "localhost:3306/" + SCHEMA).equals(configuredUrl))
                || (!ci && (endpoint + QA_OPTIONS).equals(configuredUrl)))
                || !USER.equals(property(binder, "spring.datasource.username"))
                || !"com.mysql.cj.jdbc.Driver".equals(driver)
                || password.isBlank() || password.contains("${")) {
            throw new IllegalStateException("Rental MySQL guard requires the isolated rental_test datasource"
                    + " with account rental_tester on loopback port " + port);
        }
        // Use the numeric loopback address even when the CI profile specifies localhost.
        return new Settings(!ci && configuredUrl.endsWith(QA_OPTIONS) ? endpoint + QA_OPTIONS : endpoint,
                password, port);
    }

    private static String property(Binder binder, String name) {
        return binder.bind(name, String.class).orElse("");
    }

    record Settings(String url, String password, int port) {
    }

    static final class GuardedDataSource extends AbstractDataSource {
        private final DataSource delegate;
        private final int port;

        GuardedDataSource(DataSource delegate, int port) {
            this.delegate = delegate;
            this.port = port;
        }

        @Override
        public Connection getConnection() throws SQLException {
            Connection connection = delegate.getConnection();
            try (var statement = connection.createStatement();
                 var identity = statement.executeQuery("SELECT DATABASE(), @@port, SUBSTRING_INDEX(CURRENT_USER(), '@', 1)")) {
                if (!identity.next() || !SCHEMA.equals(identity.getString(1)) || identity.getInt(2) != port
                        || !USER.equals(identity.getString(3))) {
                    throw new SQLException("Rental MySQL guard rejected the connected schema, port or account");
                }
                return connection;
            } catch (SQLException | RuntimeException failure) {
                JdbcUtils.closeConnection(connection);
                throw failure;
            }
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            throw new SQLFeatureNotSupportedException("Rental MySQL guard uses the configured test account");
        }
    }
}
