package com.fronzec.frbatchservice.testsupport;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Empties the application tables before each test class, so a class never sees rows that another class left behind
 * and the result does not depend on the order the classes run in.
 *
 * <p>Every Spring context of the run shares one MySQL container (see {@link MySqlTestcontainersConfiguration}). The
 * cleanup keeps two kinds of tables: Flyway's history, so the schema stays migrated for cached contexts, and the
 * Spring Batch {@code *_SEQ} tables, whose single row the MySQL sequence incrementer needs.
 */
public class CleanDatabaseExtension implements BeforeAllCallback {

    private static final String TABLES_TO_CLEAN = """
            SELECT table_name FROM information_schema.tables
            WHERE table_schema = DATABASE()
              AND table_type = 'BASE TABLE'
              AND table_name <> 'flyway_schema_history'
              AND table_name NOT LIKE '%\\_SEQ'
            """;

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        try (Connection connection = MySqlTestcontainersConfiguration.MYSQL.createConnection("");
                Statement statement = connection.createStatement()) {
            List<String> tables = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery(TABLES_TO_CLEAN)) {
                while (rows.next()) {
                    tables.add(rows.getString(1));
                }
            }
            // Before the first context runs Flyway the schema is empty, and there is nothing to clean.
            statement.execute("SET FOREIGN_KEY_CHECKS = 0");
            for (String table : tables) {
                statement.execute("TRUNCATE TABLE `" + table + "`");
            }
            statement.execute("SET FOREIGN_KEY_CHECKS = 1");
        }
    }
}
