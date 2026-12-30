package com.rental.rental.service;

import db.migration.V16__enforce_unique_tenant_profile_user_id;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.migration.Context;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("integration")
@ContextConfiguration(initializers = RentalMySqlTestDataSource.class)
class TenantProfileMigrationIT {
    @Autowired DataSource dataSource;

    @Test
    void stopsForDuplicateAccountsWithoutChangingContractOrDeposit() throws SQLException {
        try (var connection = dataSource.getConnection(); var sql = fixture(connection)) {
            sql.executeUpdate("""
                    INSERT INTO tenant_profiles VALUES
                    (UUID_TO_BIN('00000000-0000-0000-0000-000000000002'), @account_id)
                    """);
            var error = assertThrows(FlywayException.class, () -> migrate(connection));
            assertTrue(error.getMessage().contains("Duplicate non-null tenant profile"));
            assertEquals(2, scalar(sql, "SELECT COUNT(*) FROM tenant_profiles"));
            assertEquals(2_500_000L, depositForCanonicalContract(sql));
        }
    }

    @Test
    void stopsForDanglingContractReference() throws SQLException {
        try (var connection = dataSource.getConnection(); var sql = fixture(connection)) {
            sql.executeUpdate("INSERT INTO rental_contracts VALUES (UUID_TO_BIN(UUID()), UUID_TO_BIN(UUID()))");
            var error = assertThrows(FlywayException.class, () -> migrate(connection));
            assertTrue(error.getMessage().contains("reference missing tenant profiles"));
            assertEquals(2, scalar(sql, "SELECT COUNT(*) FROM rental_contracts"));
            assertEquals(2_500_000L, depositForCanonicalContract(sql));
        }
    }

    @Test
    void addsUniqueIndexWhileRetainingMultipleNullsAndFinancialRows() throws SQLException {
        try (var connection = dataSource.getConnection(); var sql = fixture(connection)) {
            sql.executeUpdate("""
                    INSERT INTO tenant_profiles VALUES (UUID_TO_BIN(UUID()), NULL), (UUID_TO_BIN(UUID()), NULL)
                    """);
            migrate(connection);
            var violation = assertThrows(SQLException.class, () ->
                    sql.executeUpdate("INSERT INTO tenant_profiles VALUES (UUID_TO_BIN(UUID()), @account_id)"));
            assertEquals(1062, violation.getErrorCode());
            assertEquals(2, scalar(sql, "SELECT COUNT(*) FROM tenant_profiles WHERE user_id IS NULL"));
            assertEquals(2_500_000L, depositForCanonicalContract(sql));
        }
    }

    private static void migrate(Connection connection) throws SQLException {
        Context context = mock(Context.class);
        when(context.getConnection()).thenReturn(connection);
        new V16__enforce_unique_tenant_profile_user_id().migrate(context);
    }

    private static Statement fixture(Connection connection) throws SQLException {
        // Connection-scoped tables shadow the schema migrated during application startup.
        Statement sql = connection.createStatement();
        sql.executeUpdate("""
                CREATE TEMPORARY TABLE tenant_profiles (
                    id BINARY(16) PRIMARY KEY, user_id BINARY(16)
                ) ENGINE=InnoDB
                """);
        sql.executeUpdate("""
                CREATE TEMPORARY TABLE rental_contracts (
                    id BINARY(16) PRIMARY KEY, tenant_profile_id BINARY(16) NOT NULL
                ) ENGINE=InnoDB
                """);
        sql.executeUpdate("""
                CREATE TEMPORARY TABLE contract_deposits (
                    contract_id BINARY(16), applied_amount BIGINT NOT NULL
                ) ENGINE=InnoDB
                """);
        sql.execute("SET @profile_id = UUID_TO_BIN(UUID()), @contract_id = UUID_TO_BIN(UUID()), @account_id = UUID_TO_BIN(UUID())");
        sql.executeUpdate("INSERT INTO tenant_profiles VALUES (@profile_id, @account_id)");
        sql.executeUpdate("INSERT INTO rental_contracts VALUES (@contract_id, @profile_id)");
        sql.executeUpdate("INSERT INTO contract_deposits VALUES (@contract_id, 1500000), (@contract_id, 1000000)");
        return sql;
    }

    private static long depositForCanonicalContract(Statement sql) throws SQLException {
        return scalar(sql, """
                SELECT SUM(d.applied_amount) FROM contract_deposits d
                JOIN rental_contracts c ON c.id = d.contract_id
                JOIN tenant_profiles t ON t.id = c.tenant_profile_id
                WHERE c.id = @contract_id AND t.id = @profile_id AND t.user_id = @account_id
                """);
    }

    private static long scalar(Statement sql, String query) throws SQLException {
        try (var rows = sql.executeQuery(query)) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }
}
