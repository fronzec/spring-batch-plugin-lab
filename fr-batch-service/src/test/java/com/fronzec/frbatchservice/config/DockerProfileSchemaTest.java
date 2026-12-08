/* 2024-2026 */
package com.fronzec.frbatchservice.config;

import com.fronzec.frbatchservice.testsupport.MySqlTestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;

/** Starts the application with the {@code docker} profile against an empty database. */
@SpringBootTest
@ActiveProfiles("docker")
class DockerProfileSchemaTest extends AbstractProfileSchemaTest {

    @DynamicPropertySource
    static void emptyDatabase(DynamicPropertyRegistry registry) {
        MySQLContainer mysql = MySqlTestcontainersConfiguration.container();
        String jdbcUrl = MySqlTestcontainersConfiguration.createEmptyDatabase("docker_profile_schema");
        // The profile points at the docker-compose host "mysql" and reads the root password from DB_PASSWORD.
        registry.add("datasources.main.jdbcUrl", () -> jdbcUrl);
        registry.add("DB_PASSWORD", mysql::getPassword);
        // The profile stores JARs under /data/plugins/jars, which does not exist on a developer machine or CI runner.
        registry.add("fr-batch-service.plugins.jar-dir", () -> "./target/test-plugins/jars/");
    }
}
