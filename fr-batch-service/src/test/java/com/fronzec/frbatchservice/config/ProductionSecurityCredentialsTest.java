/* 2024-2026 */
package com.fronzec.frbatchservice.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.assertj.AssertableWebApplicationContext;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.core.env.MapPropertySource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * Starts {@link SecurityConfig} with the {@code production} profile and its real properties file, configured through
 * the {@code APP_SECURITY_*} environment variables the profile documents, and checks that a missing or unusable
 * password stops the startup.
 *
 * <p>Loads only the security configuration, through {@link ConfigDataApplicationContextInitializer}, so no database is
 * needed. The variables are supplied as a property source that keeps each value exactly as given, as the environment
 * would, so a whitespace-only value is not trimmed; a variable left out stands for one that is unset.
 */
class ProductionSecurityCredentialsTest {

    /** BCrypt hash of {@code secret}. */
    private static final String PASSWORD_HASH = "{bcrypt}$2y$10$r9rr9rc.6NdjRX4FsSJ.5.qFGa8qJ.HeXRCNGXZO6qL.N.P6RlsuW";

    private static final String ADMIN_VARIABLE = "APP_SECURITY_ADMIN_PASSWORD";

    private static final String VIEWER_VARIABLE = "APP_SECURITY_VIEWER_PASSWORD";

    /** Start of the error for a missing or blank password. */
    private static final String NOT_SET = "is not set";

    /** Start of the error for a password the encoder cannot read. */
    private static final String NOT_READABLE = "is not a password hash the password encoder can read";

    private static WebApplicationContextRunner productionRunner(Map<String, Object> variables) {
        return new WebApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> context.getEnvironment()
                        .getPropertySources()
                        .addFirst(new MapPropertySource("environmentVariables", variables)))
                .withUserConfiguration(SecurityConfig.class)
                .withPropertyValues("spring.profiles.active=production");
    }

    @Test
    void startsWithBothHashesAndBothUsersSignIn() {
        productionRunner(Map.of(ADMIN_VARIABLE, PASSWORD_HASH, VIEWER_VARIABLE, PASSWORD_HASH))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(signIn(context, "admin", "secret").getAuthorities())
                            .extracting(GrantedAuthority::getAuthority)
                            .contains("ROLE_PLUGIN_ADMIN")
                            .doesNotContain("ROLE_PLUGIN_VIEWER");
                    assertThat(signIn(context, "viewer", "secret").getAuthorities())
                            .extracting(GrantedAuthority::getAuthority)
                            .contains("ROLE_PLUGIN_VIEWER")
                            .doesNotContain("ROLE_PLUGIN_ADMIN");
                });
    }

    @Test
    void failsWhenTheAdminPasswordIsUnset() {
        productionRunner(Map.of(VIEWER_VARIABLE, PASSWORD_HASH))
                .run(context -> assertFailsNaming(context, ADMIN_VARIABLE, NOT_SET));
    }

    @Test
    void failsWhenTheViewerPasswordIsUnset() {
        productionRunner(Map.of(ADMIN_VARIABLE, PASSWORD_HASH))
                .run(context -> assertFailsNaming(context, VIEWER_VARIABLE, NOT_SET));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void failsWhenTheAdminPasswordIsBlank(String blank) {
        productionRunner(Map.of(ADMIN_VARIABLE, blank, VIEWER_VARIABLE, PASSWORD_HASH))
                .run(context -> assertFailsNaming(context, ADMIN_VARIABLE, NOT_SET));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void failsWhenTheViewerPasswordIsBlank(String blank) {
        productionRunner(Map.of(ADMIN_VARIABLE, PASSWORD_HASH, VIEWER_VARIABLE, blank))
                .run(context -> assertFailsNaming(context, VIEWER_VARIABLE, NOT_SET));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"secret", "$2y$10$r9rr9rc.6NdjRX4FsSJ.5.qFGa8qJ.HeXRCNGXZO6qL.N.P6RlsuW", "{unknown}secret"})
    void failsWhenAPasswordIsNotAnEncodedHash(String password) {
        productionRunner(Map.of(ADMIN_VARIABLE, PASSWORD_HASH, VIEWER_VARIABLE, password))
                .run(context -> {
                    assertFailsNaming(context, VIEWER_VARIABLE, NOT_READABLE);
                    assertThat(context.getStartupFailure())
                            .rootCause()
                            .message()
                            .doesNotContain(password);
                });
    }

    @Test
    void failsWithoutAnyProfileBecauseNoPasswordIsSet() {
        new WebApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withUserConfiguration(SecurityConfig.class)
                .run(context -> assertFailsNaming(context, ADMIN_VARIABLE, NOT_SET));
    }

    private static void assertFailsNaming(AssertableWebApplicationContext context, String variable, String reason) {
        assertThat(context).hasFailed();
        assertThat(context.getStartupFailure())
                .rootCause()
                .message()
                .contains(variable)
                .contains(reason);
    }

    private static Authentication signIn(AssertableWebApplicationContext context, String user, String password) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(context.getBean(UserDetailsService.class));
        provider.setPasswordEncoder(context.getBean(PasswordEncoder.class));
        return provider.authenticate(UsernamePasswordAuthenticationToken.unauthenticated(user, password));
    }
}
