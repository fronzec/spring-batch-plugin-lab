/* 2024-2025 */
package com.fronzec.frbatchservice.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.NoOpPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Spring Security baseline for the plugin-management REST API.
 *
 * <p>Disabled in the {@code test} profile so 88+ existing integration/unit tests
 * continue to run without authentication. Security-specific integration tests use
 * {@code @WebMvcTest} with {@code @WithMockUser} on a non-test profile context.
 *
 * <h3>Authorization rules</h3>
 * <ul>
 *   <li>{@code GET /jobs/plugins} — public (plugin discovery)</li>
 *   <li>{@code GET /jobs/**} — {@code PLUGIN_VIEWER} or {@code PLUGIN_ADMIN}</li>
 *   <li>{@code POST /jobs/**}, {@code PUT /jobs/**}, {@code DELETE /jobs/**} — {@code PLUGIN_ADMIN}</li>
 *   <li>{@code POST /data/**} — {@code PLUGIN_ADMIN} (destructive data-reset; not active in production)</li>
 *   <li>{@code /actuator/health} — public</li>
 * </ul>
 *
 * <h3>Wire protocol</h3>
 * HTTP Basic authentication over a stateless session, with CSRF disabled (REST
 * API consumed by machines, not browsers).
 */
@Configuration
@EnableWebSecurity
@Profile("!test")
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfig {

    /**
     * Sample input matched against each stored password to check that the encoder can read it. It must not be empty:
     * the encoders return {@code false} for an empty input without reading the stored value.
     */
    private static final String ENCODER_PROBE = "startup-check";

    private final SecurityProperties securityProperties;

    public SecurityConfig(SecurityProperties securityProperties) {
        this.securityProperties = securityProperties;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.requestMatchers("/actuator/health")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/jobs/plugins")
                        .permitAll()
                        .requestMatchers(HttpMethod.GET, "/jobs/**")
                        .hasAnyRole("PLUGIN_VIEWER", "PLUGIN_ADMIN")
                        .requestMatchers("/jobs/**")
                        .hasRole("PLUGIN_ADMIN")
                        .requestMatchers("/data/**")
                        .hasRole("PLUGIN_ADMIN")
                        .anyRequest()
                        .authenticated())
                .httpBasic(Customizer.withDefaults());

        return http.build();
    }

    /**
     * Builds the admin and viewer users, after checking that each password is set and that the active password
     * encoder can read it.
     *
     * <p>Spring Security would accept a missing or empty password, and a value its encoder cannot read only fails
     * at sign-in. The service would then start and look healthy while nobody can sign in. The checks turn each of
     * these cases into a startup failure that names the environment variable the {@code production} profile reads.
     *
     * @param passwordEncoder the encoder of the active profile
     * @return the in-memory users
     * @throws IllegalStateException if a password is missing, blank, or not readable by {@code passwordEncoder}
     */
    @Bean
    public UserDetailsService userDetailsService(PasswordEncoder passwordEncoder) {
        UserDetails admin = User.withUsername(securityProperties.getAdminUser())
                .password(usablePassword(
                        securityProperties.getAdminPassword(),
                        "app.security.admin-password",
                        "APP_SECURITY_ADMIN_PASSWORD",
                        passwordEncoder))
                .roles("PLUGIN_ADMIN")
                .build();

        UserDetails viewer = User.withUsername(securityProperties.getViewerUser())
                .password(usablePassword(
                        securityProperties.getViewerPassword(),
                        "app.security.viewer-password",
                        "APP_SECURITY_VIEWER_PASSWORD",
                        passwordEncoder))
                .roles("PLUGIN_VIEWER")
                .build();

        return new InMemoryUserDetailsManager(admin, viewer);
    }

    /**
     * Returns {@code password} if it is set and {@code passwordEncoder} can read it.
     *
     * <p>Matching a sample input against the stored value is how the check asks the encoder: the delegating encoder
     * of the {@code production} profile throws {@link IllegalArgumentException} for a value without a known
     * {@code {id}} prefix. The error never includes the value, which may be a real password.
     *
     * @param password the configured password, possibly {@code null}
     * @param property the property the password is bound from
     * @param variable the environment variable the {@code production} profile reads it from
     * @param passwordEncoder the encoder of the active profile
     * @return {@code password}, unchanged
     * @throws IllegalStateException if the password is missing, blank, or not readable by {@code passwordEncoder}
     */
    private static String usablePassword(
            String password, String property, String variable, PasswordEncoder passwordEncoder) {
        if (password == null || password.isBlank()) {
            throw new IllegalStateException(("%s is not set. With the production profile, set the %s environment"
                            + " variable to a {bcrypt} password hash.")
                    .formatted(property, variable));
        }
        try {
            passwordEncoder.matches(ENCODER_PROBE, password);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(("%s is not a password hash the password encoder can read. With the"
                            + " production profile, set the %s environment variable to a {bcrypt} password hash.")
                    .formatted(property, variable));
        }
        return password;
    }

    /**
     * Plain-text password encoder for non-production profiles (dev, docker, default).
     *
     * <p>Scoped to {@code @Profile("!production")} so that exactly one {@link
     * PasswordEncoder} bean is active per profile — in production the {@link
     * #productionPasswordEncoder()} delegating encoder is used instead. Without
     * this scoping both beans would coexist under the {@code production} profile,
     * making the {@code PasswordEncoder} dependency ambiguous.
     *
     * <p>The {@code {noop}} prefix in property files is a convention hint for the
     * migration path, but the raw value is stored because this encoder does not
     * interpret prefixes.
     */
    @Bean
    @Profile("!production")
    public PasswordEncoder passwordEncoder() {
        return NoOpPasswordEncoder.getInstance();
    }

    /**
     * Production-grade password encoder using Spring Security's
     * {@link org.springframework.security.crypto.factory.PasswordEncoderFactories
     * DelegatingPasswordEncoder}.
     *
     * <p>Active only when the {@code production} profile is active. Reads the
     * password prefix ({@code {bcrypt}}, {@code {noop}}, {@code {pbkdf2}}, etc.)
     * from the stored value and delegates to the appropriate encoder. This allows
     * gradual migration from {@code {noop}} plain-text to {@code {bcrypt}} hashes
     * without code changes — only the property values and active profile differ.
     *
     * <p>When the {@code production} profile is NOT active, the
     * {@link #passwordEncoder()} bean (NoOp) is used instead.
     */
    @Bean
    @Profile("production")
    public PasswordEncoder productionPasswordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }
}
