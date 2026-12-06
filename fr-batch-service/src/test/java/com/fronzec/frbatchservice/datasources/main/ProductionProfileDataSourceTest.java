package com.fronzec.frbatchservice.datasources.main;

import static org.assertj.core.api.Assertions.assertThat;

import com.fronzec.frbatchservice.testsupport.CleanDatabaseExtension;
import com.fronzec.frbatchservice.testsupport.MySqlTestcontainersConfiguration;
import java.sql.Connection;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Starts the application with the {@code production} profile, configured only through the environment variables that
 * profile documents ({@code DB_*} and {@code APP_SECURITY_*}), against the shared MySQL container.
 */
@SpringBootTest
@ActiveProfiles("production")
@ExtendWith(CleanDatabaseExtension.class)
class ProductionProfileDataSourceTest {

    /** BCrypt hash of {@code secret}; the production profile requires hashed credentials. */
    private static final String PASSWORD_HASH = "{bcrypt}$2y$10$r9rr9rc.6NdjRX4FsSJ.5.qFGa8qJ.HeXRCNGXZO6qL.N.P6RlsuW";

    private static final MySQLContainer MYSQL = MySqlTestcontainersConfiguration.container();

    @Autowired
    private ApplicationContext context;

    @DynamicPropertySource
    static void productionEnvironment(DynamicPropertyRegistry registry) {
        registry.add("DB_HOST", MYSQL::getHost);
        registry.add("DB_PORT", () -> MYSQL.getMappedPort(3306));
        registry.add("DB_NAME", MYSQL::getDatabaseName);
        registry.add("DB_USERNAME", MYSQL::getUsername);
        registry.add("DB_PASSWORD", MYSQL::getPassword);
        registry.add("APP_SECURITY_ADMIN_PASSWORD", () -> PASSWORD_HASH);
        registry.add("APP_SECURITY_VIEWER_PASSWORD", () -> PASSWORD_HASH);
        // The profile stores JARs under /data/plugins/jars, which does not exist on a developer machine or CI runner.
        registry.add("fr-batch-service.plugins.jar-dir", () -> "./target/test-plugins/jars/");
    }

    @Test
    void connectsOneDataSourceToTheDatabaseNamedByTheDbVariables() throws Exception {
        Map<String, DataSource> dataSources = context.getBeansOfType(DataSource.class);

        assertThat(dataSources).containsOnlyKeys("dataSource");
        try (Connection connection = dataSources.get("dataSource").getConnection()) {
            assertThat(connection.getMetaData().getURL())
                    .startsWith("jdbc:mysql://%s:%d/%s"
                            .formatted(MYSQL.getHost(), MYSQL.getMappedPort(3306), MYSQL.getDatabaseName()));
            assertThat(connection.getMetaData().getUserName()).startsWith(MYSQL.getUsername() + "@");
        }
    }
}
