package com.rental.auth;

import com.rental.auth.dto.request.RegisterRequest;
import com.rental.auth.dto.request.RoleChangeRequest;
import com.rental.auth.dto.request.UserStatusRequest;
import com.rental.auth.entity.AppUser;
import com.rental.auth.enums.Role;
import com.rental.auth.enums.UserStatus;
import com.rental.auth.repository.UserRepository;
import com.rental.auth.service.AuthService;
import com.rental.auth.service.UserManagementService;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.hibernate.SessionFactory;
import org.hibernate.boot.model.naming.Identifier;
import org.hibernate.boot.model.naming.PhysicalNamingStrategyStandardImpl;
import org.hibernate.cfg.Configuration;
import org.hibernate.engine.jdbc.env.spi.JdbcEnvironment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "GITHUB_ACTIONS", matches = "true")
class AccountVersionUpgradeIntegrationTest {
    private static final String LEGACY_COLUMNS =
            "id, username, password_hash, full_name, email, phone, google_sub, role, status, "
                    + "token_version, created_at, updated_at";

    @Autowired DataSource dataSource;
    @Autowired AuthService auth;
    @Autowired UserManagementService management;
    @Autowired UserRepository users;

    @Test
    void populatedLegacyUsersTableUpgradesWithoutResettingSecurityState() throws Exception {
        assertIsolatedCiDatabase();
        var jdbc = new JdbcTemplate(dataSource);
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String table = "auth_upgrade_" + suffix;
        String activeUsername = "up_a_" + suffix;
        String lockedUsername = "up_l_" + suffix;

        // Only synthetic accounts created for this test are copied.
        var active = auth.register(new RegisterRequest(activeUsername, "Customer@12345",
                "Active Fixture", activeUsername + "@example.com", null));
        var locked = auth.register(new RegisterRequest(lockedUsername, "Customer@12345",
                "Locked Fixture", lockedUsername + "@example.com", null));
        UUID owner = users.findByUsernameIgnoreCase("owner").orElseThrow().getId();
        auth.logoutAll(active.id());
        management.setRole(owner, locked.id(), new RoleChangeRequest(Role.STAFF,
                "Upgrade fixture", null, false));
        management.setStatus(locked.id(), new UserStatusRequest(UserStatus.LOCKED));

        // Copy the actual current table shape, then remove the sole new column
        // on a uniquely named shadow table to reconstruct the old users shape.
        // Never alter or drop the application's users table.
        jdbc.execute("CREATE TABLE " + table + " LIKE users");
        try {
            jdbc.execute("ALTER TABLE " + table + " DROP COLUMN row_version");
            assertEquals(0, versionColumnCount(jdbc, table));
            assertEquals(2, jdbc.update("INSERT INTO " + table + " (" + LEGACY_COLUMNS + ") "
                    + "SELECT " + LEGACY_COLUMNS + " FROM users WHERE username IN (?, ?)",
                    activeUsername, lockedUsername));

            var before = snapshot(jdbc, table);
            assertEquals(2, before.size());
            assertEquals(1L, epoch(jdbc, table, activeUsername));
            assertEquals(2L, epoch(jdbc, table, lockedUsername));

            // Real AppUser ORM mapping and Hibernate's update schema action,
            // restricted to this shadow table, not the live application tables.
            try (SessionFactory factory = openUpgradeFactory(table)) {
                assertEquals(1, versionColumnCount(jdbc, table));
                var column = jdbc.queryForMap("SELECT DATA_TYPE AS data_type, IS_NULLABLE AS is_nullable, "
                        + "COLUMN_DEFAULT AS column_default FROM information_schema.columns "
                        + "WHERE table_schema = DATABASE() AND table_name = ? AND column_name = 'row_version'",
                        table);
                assertEquals("bigint", column.get("data_type"));
                assertEquals("NO", column.get("is_nullable"));
                assertEquals("0", String.valueOf(column.get("column_default")));
                assertTrue(before.equals(snapshot(jdbc, table)),
                        "Legacy account values changed during additive upgrade");
                assertEquals(0L, revision(jdbc, table, activeUsername));
                assertEquals(0L, revision(jdbc, table, lockedUsername));

                factory.inTransaction(session -> {
                    AppUser account = session.find(AppUser.class, active.id());
                    assertNotNull(account);
                    assertEquals(Role.CUSTOMER, account.getRole());
                    assertEquals(UserStatus.ACTIVE, account.getStatus());
                    assertEquals(1L, account.getTokenVersion());
                    account.setFullName("Updated After Upgrade");

                    AppUser other = session.find(AppUser.class, locked.id());
                    assertNotNull(other);
                    assertEquals(Role.STAFF, other.getRole());
                    assertEquals(UserStatus.LOCKED, other.getStatus());
                    assertEquals(2L, other.getTokenVersion());
                });
                assertEquals(1L, revision(jdbc, table, activeUsername));
                assertEquals(0L, revision(jdbc, table, lockedUsername));
                assertEquals(1L, epoch(jdbc, table, activeUsername));
                assertEquals(2L, epoch(jdbc, table, lockedUsername));
            }

            // A second update/startup must not reset a revision already in use.
            var afterFirstWrite = snapshot(jdbc, table);
            try (SessionFactory ignored = openUpgradeFactory(table)) {
                assertEquals(1L, revision(jdbc, table, activeUsername));
                assertEquals(0L, revision(jdbc, table, lockedUsername));
                assertTrue(afterFirstWrite.equals(snapshot(jdbc, table)),
                        "Repeated schema update modified account values");
            }

            assertEquals("Active Fixture", users.findById(active.id()).orElseThrow().getFullName());
            assertEquals(1, management.roleHistory(locked.id()).size());
        } finally {
            jdbc.execute("DROP TABLE " + table);
        }
    }

    private void assertIsolatedCiDatabase() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertEquals("auth_test_db", connection.getCatalog());
            String url = connection.getMetaData().getURL();
            assertTrue(url.equals("jdbc:mysql://127.0.0.1:3306/auth_test_db")
                    || url.startsWith("jdbc:mysql://127.0.0.1:3306/auth_test_db?"),
                    "Schema-upgrade fixture requires the isolated GitHub CI MySQL URL");
        }
        var jdbc = new JdbcTemplate(dataSource);
        String currentUser = jdbc.queryForObject("SELECT CURRENT_USER()", String.class);
        assertTrue(currentUser != null && currentUser.startsWith("auth_tester@"),
                "Schema-upgrade fixture requires the restricted Auth CI account");
    }

    private SessionFactory openUpgradeFactory(String table) {
        var configuration = new Configuration();
        configuration.addAnnotatedClass(AppUser.class);
        configuration.getProperties().put("hibernate.connection.datasource", dataSource);
        configuration.setProperty("hibernate.hbm2ddl.auto", "update");
        configuration.setProperty("hibernate.hbm2ddl.halt_on_error", "true");
        configuration.setProperty("hibernate.jdbc.time_zone", "UTC");
        configuration.setPhysicalNamingStrategy(new PhysicalNamingStrategyStandardImpl() {
            @Override
            public Identifier toPhysicalTableName(Identifier name, JdbcEnvironment environment) {
                if (!"users".equals(name.getText())) {
                    throw new IllegalStateException("Unexpected table in isolated upgrade mapping");
                }
                return Identifier.toIdentifier(table);
            }
        });
        return configuration.buildSessionFactory();
    }

    private int versionColumnCount(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns "
                + "WHERE table_schema = DATABASE() AND table_name = ? AND column_name = 'row_version'",
                Integer.class, table);
    }

    private List<Map<String, Object>> snapshot(JdbcTemplate jdbc, String table) {
        // HEX makes binary UUIDs comparable by value; never print the snapshots
        // (they include synthetic password hashes).
        return jdbc.queryForList("SELECT HEX(id) AS id, username, password_hash, full_name, email, "
                + "phone, google_sub, role, status, token_version, created_at, updated_at "
                + "FROM " + table + " ORDER BY username");
    }

    private long revision(JdbcTemplate jdbc, String table, String username) {
        return jdbc.queryForObject("SELECT row_version FROM " + table + " WHERE username = ?",
                Long.class, username);
    }

    private long epoch(JdbcTemplate jdbc, String table, String username) {
        return jdbc.queryForObject("SELECT token_version FROM " + table + " WHERE username = ?",
                Long.class, username);
    }
}
