package com.fronzec.frbatchservice.testsupport;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.context.annotation.Import;

/**
 * Runs a Spring context test against the shared MySQL container, starting from empty application tables.
 *
 * <p>Requires Docker. See {@link MySqlTestcontainersConfiguration} and {@link CleanDatabaseExtension}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Import(MySqlTestcontainersConfiguration.class)
@ExtendWith(CleanDatabaseExtension.class)
public @interface MySqlIntegrationTest {}
