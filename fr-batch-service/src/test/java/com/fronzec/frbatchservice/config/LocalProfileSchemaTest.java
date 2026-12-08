/* 2024-2026 */
package com.fronzec.frbatchservice.config;

import com.fronzec.frbatchservice.testsupport.MySqlTestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;

/** Starts the application with the {@code local} profile against an empty database. */
@SpringBootTest
@ActiveProfiles("local")
class LocalProfileSchemaTest extends AbstractProfileSchemaTest {

    @DynamicPropertySource
    static void emptyDatabase(DynamicPropertyRegistry registry) {
        MySQLContainer mysql = MySqlTestcontainersConfiguration.container();
        String jdbcUrl = MySqlTestcontainersConfiguration.createEmptyDatabase("local_profile_schema");
        // The profile points at root on localhost:3306 with an empty password.
        registry.add("datasources.main.jdbcUrl", () -> jdbcUrl);
        registry.add("datasources.main.password", mysql::getPassword);
    }
}
