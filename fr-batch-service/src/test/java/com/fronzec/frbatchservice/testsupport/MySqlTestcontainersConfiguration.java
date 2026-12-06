package com.fronzec.frbatchservice.testsupport;

import org.flywaydb.core.Flyway;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Starts one MySQL container for the whole test run, builds its schema with the real Flyway migrations, and points
 * the application datasource at it.
 *
 * <p>The application builds its own {@code dataSource} bean from the {@code datasources.main.*} keys (see
 * {@code JpaConfig}), so Spring Boot's {@code @ServiceConnection} would not reach it. This configuration maps the
 * container's coordinates onto those keys instead. Spring Boot does not run Flyway here either: its Flyway
 * auto-configuration lives in {@code spring-boot-flyway}, which the service does not depend on. The migrations
 * therefore run once, right after the container starts, the same way {@code FlywayMigrationRunner} runs them for
 * the {@code local} profile.
 *
 * <p>The container is static, so every Spring context of the run shares it and it starts once. Testcontainers
 * removes it when the JVM exits.
 */
@TestConfiguration(proxyBeanMethods = false)
public class MySqlTestcontainersConfiguration {

    /** Same image as the {@code contract-test} CI job. */
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.2.0");

    static {
        MYSQL.start();
        Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    /**
     * Returns the shared, already migrated container, for tests that wire the datasource themselves.
     *
     * @return the running MySQL container
     */
    public static MySQLContainer container() {
        return MYSQL;
    }

    @Bean
    DynamicPropertyRegistrar mysqlDatasourceProperties() {
        return registry -> {
            registry.add("datasources.main.jdbcUrl", MYSQL::getJdbcUrl);
            registry.add("datasources.main.username", MYSQL::getUsername);
            registry.add("datasources.main.password", MYSQL::getPassword);
        };
    }
}
