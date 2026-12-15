package com.mahindra.iot.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.config.http.SessionCreationPolicy;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Value("${argus.dashboard.username}")
    private String username;

    @Value("${argus.dashboard.password}")
    private String password;

    @Value("${platform.environment:demo}")
    private String environment;

    private static final String DEFAULT_PASSWORD = "changeme";

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(
                                "/api/v1/health",
                                "/api/platform/status"
                        ).permitAll()
                        .anyRequest().authenticated()
                )
                .httpBasic(Customizer.withDefaults())
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                );
        return http.build();
    }

    @Bean
    public UserDetailsService users() {
        validateDashboardPassword(password, environment);
        UserDetails user = User.builder()
                .username(username)
                .password("{noop}" + password)
                .roles("OPERATOR")
                .build();
        return new InMemoryUserDetailsManager(user);
    }

    /**
     * Refuses to start with no dashboard password, or with the shipped default outside a
     * demo/local environment; the default only produces a warning in demo mode.
     */
    static void validateDashboardPassword(String password, String environment) {
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("argus.dashboard.password (ARGUS_DASHBOARD_PASS) must be set");
        }
        if (DEFAULT_PASSWORD.equals(password)) {
            String env = environment == null ? "" : environment.trim().toLowerCase();
            if (!env.equals("demo") && !env.equals("local")) {
                throw new IllegalStateException(
                        "Default dashboard password is not allowed in environment '" + environment
                                + "'; set ARGUS_DASHBOARD_PASS");
            }
            LOG.warn("Dashboard is using the default password; set ARGUS_DASHBOARD_PASS before exposing it");
        }
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SecurityConfig.class);
}
