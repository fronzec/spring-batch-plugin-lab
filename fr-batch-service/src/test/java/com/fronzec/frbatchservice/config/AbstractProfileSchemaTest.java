/* 2024-2026 */
package com.fronzec.frbatchservice.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Checks that starting the application with one profile against an empty database builds the full schema from the
 * Flyway migrations.
 *
 * <p>Each subclass starts the application with its profile and points it at a database of its own, created empty in
 * the shared MySQL container by {@link
 * com.fronzec.frbatchservice.testsupport.MySqlTestcontainersConfiguration#createEmptyDatabase(String)}.
 */
abstract class AbstractProfileSchemaTest {

    private static final Pattern MIGRATION_VERSION = Pattern.compile("V(\\d+)__.*\\.sql");

    @Autowired
    private DataSource dataSource;

    @Test
    void appliesEveryMigrationOnTheClasspath() throws IOException {
        List<String> applied = new JdbcTemplate(dataSource).queryForList("""
                        SELECT version FROM flyway_schema_history
                        WHERE success = 1 AND version IS NOT NULL
                        ORDER BY installed_rank
                        """, String.class);

        assertThat(applied).isNotEmpty().containsExactlyElementsOf(migrationVersions());
    }

    @Test
    void createsTheApplicationAndSpringBatchTables() {
        List<String> tables = new JdbcTemplate(dataSource)
                .queryForList(
                        "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE()",
                        String.class);

        assertThat(tables)
                .contains(
                        "job_definitions",
                        "job_executions_audit",
                        "BATCH_JOB_INSTANCE",
                        "BATCH_JOB_EXECUTION",
                        "BATCH_STEP_EXECUTION");
    }

    private static List<String> migrationVersions() throws IOException {
        Resource[] migrations =
                new PathMatchingResourcePatternResolver().getResources("classpath:db/migration/V*__*.sql");
        return Arrays.stream(migrations)
                .map(Resource::getFilename)
                .map(MIGRATION_VERSION::matcher)
                .filter(Matcher::matches)
                .map(matcher -> Integer.parseInt(matcher.group(1)))
                .sorted()
                .map(String::valueOf)
                .toList();
    }
}
