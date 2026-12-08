/* 2024-2026 */
package com.fronzec.frbatchservice.config;

import com.fronzec.frbatchservice.testsupport.MySqlTestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Starts the application with the {@code production} profile against an empty database, configured only through the
 * environment variables that profile documents.
 */
@SpringBootTest
@ActiveProfiles("production")
class ProductionProfileSchemaTest extends AbstractProfileSchemaTest {

    private static final String DATABASE = "production_profile_schema";

    /** BCrypt hash of {@code secret}; the production profile requires hashed credentials. */
    private static final String PASSWORD_HASH = "{bcrypt}$2y$10$r9rr9rc.6NdjRX4FsSJ.5.qFGa8qJ.HeXRCNGXZO6qL.N.P6RlsuW";

    @DynamicPropertySource
    static void emptyDatabase(DynamicPropertyRegistry registry) {
        MySQLContainer mysql = MySqlTestcontainersConfiguration.container();
        MySqlTestcontainersConfiguration.createEmptyDatabase(DATABASE);
        registry.add("DB_HOST", mysql::getHost);
        registry.add("DB_PORT", () -> mysql.getMappedPort(3306));
        registry.add("DB_NAME", () -> DATABASE);
        registry.add("DB_USERNAME", () -> "root");
        registry.add("DB_PASSWORD", mysql::getPassword);
        registry.add("APP_SECURITY_ADMIN_PASSWORD", () -> PASSWORD_HASH);
        registry.add("APP_SECURITY_VIEWER_PASSWORD", () -> PASSWORD_HASH);
        // The profile stores JARs under /data/plugins/jars, which does not exist on a developer machine or CI runner.
        registry.add("fr-batch-service.plugins.jar-dir", () -> "./target/test-plugins/jars/");
    }
}
