package com.fronzec.frbatchservice.testsupport;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Starts one MySQL container for the whole test run and points the application datasource at it.
 *
 * <p>The application builds its own {@code dataSource} bean from the {@code datasources.main.*} keys (see
 * {@code JpaConfig}), so Spring Boot's {@code @ServiceConnection} would not reach it. This configuration maps the
 * container's coordinates onto those keys instead. Each Spring context builds the schema the way every profile does:
 * Spring Boot's Flyway auto-configuration runs the real migrations at startup, and does nothing once they are applied.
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
    }

    /**
     * Returns the shared container, for tests that wire the datasource themselves.
     *
     * @return the running MySQL container
     */
    public static MySQLContainer container() {
        return MYSQL;
    }

    /**
     * Creates an empty database in the shared container, for tests that check how the application builds a schema
     * from nothing. The container's root user owns it, and its password is the container's password.
     *
     * @param name the database name, unique to the calling test class
     * @return the JDBC URL of the new database
     */
    public static String createEmptyDatabase(String name) {
        try (Connection connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS `" + name + "`");
            statement.execute("CREATE DATABASE `" + name + "`");
        } catch (SQLException e) {
            throw new IllegalStateException("Could not create the database " + name, e);
        }
        return "jdbc:mysql://%s:%d/%s".formatted(MYSQL.getHost(), MYSQL.getMappedPort(3306), name);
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
