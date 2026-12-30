package db.migration;

import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;

import java.sql.SQLException;
import java.sql.Statement;

public class V16__enforce_unique_tenant_profile_user_id extends BaseJavaMigration {
    @Override
    public boolean canExecuteInTransaction() {
        return false;
    }

    @Override
    public void migrate(Context context) throws SQLException {
        try (Statement statement = context.getConnection().createStatement()) {
            requireNoRows(statement, """
                    SELECT 1 FROM tenant_profiles
                    WHERE user_id IS NOT NULL GROUP BY user_id HAVING COUNT(*) > 1 LIMIT 1
                    """, "Duplicate non-null tenant profile user IDs require reviewed reconciliation");
            requireNoRows(statement, """
                    SELECT 1 FROM rental_contracts c
                    LEFT JOIN tenant_profiles t ON t.id = c.tenant_profile_id
                    WHERE t.id IS NULL LIMIT 1
                    """, "Rental contracts reference missing tenant profiles");

            // MySQL/InnoDB applies this single DDL atomically, including a duplicate check at index creation.
            statement.executeUpdate("""
                    ALTER TABLE tenant_profiles ADD CONSTRAINT uq_tenant_profiles_user_id UNIQUE (user_id)
                    """);
        }
    }

    private static void requireNoRows(Statement statement, String sql, String message) throws SQLException {
        try (var rows = statement.executeQuery(sql)) {
            if (rows.next()) {
                throw new FlywayException(message);
            }
        }
    }
}
