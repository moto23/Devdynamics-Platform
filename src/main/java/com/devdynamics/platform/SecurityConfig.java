package com.devdynamics.platform;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;
import java.util.Arrays;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.security.servlet.EndpointRequest;
import org.springframework.boot.actuate.health.HealthEndpoint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;

@Configuration(proxyBeanMethods = false)
class SecurityConfig {
    private static final Pattern KEY = Pattern.compile("[!-~](?:[ -~]*[!-~])?");
    private static final String[] PUBLIC_DATA = {"/api/public/repositories", "/api/public/search",
            "/api/public/snapshot", "/api/public/analytics/summary", "/api/public/analytics/commit-trends",
            "/api/public/analytics/pr-cycle-time", "/api/public/analytics/atlas", "/api/public/analytics/constellation",
            "/api/public/analytics/pr-intelligence", "/api/public/analytics/coverage", "/api/public/operations"};
    private static final String[] PUBLIC_UI = { WorkspacePage.ROOT, WorkspacePage.DASHBOARD, "/media/flow-study.svg", WorkspacePage.REPOSITORIES, WorkspacePage.REPOSITORY,
            WorkspacePage.COMMITS, WorkspacePage.PULLS, WorkspacePage.CONTRIBUTORS, WorkspacePage.SEARCH,
            WorkspacePage.SYSTEM, "/index.html", "/workspace.json", "/*.js", "/*.css", "/media/*.woff2", "/favicon.ico",
            "/third-party/manrope-OFL.txt", "/third-party/licenses.txt" };

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, @Value("${devdynamics.admin-key}") String key,
            @Value("${devdynamics.metrics-key}") String metricsKey,
            @Value("${DEVDYNAMICS_PUBLIC_ORIGINS:}") String origins)
            throws Exception {
        if (!KEY.matcher(key).matches()) {
            throw new IllegalStateException("DEVDYNAMICS_ADMIN_KEY must be printable ASCII without surrounding spaces.");
        }
        if (!metricsKey.isEmpty() && !KEY.matcher(metricsKey).matches()) {
            throw new IllegalStateException("DEVDYNAMICS_METRICS_KEY must be printable ASCII without surrounding spaces.");
        }
        byte[] expectedKey = key.getBytes(StandardCharsets.UTF_8);
        byte[] expectedMetricsKey = metricsKey.getBytes(StandardCharsets.UTF_8);

        return http
                // The API uses an explicit header and has no cookie or HTTP Basic credentials.
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .cors(cors -> cors.configurationSource(publicCors(origins)))
                .requestCache(AbstractHttpConfigurer::disable)
                .headers(headers -> headers.contentSecurityPolicy(policy -> policy.policyDirectives(
                        "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                                + "form-action 'self'; frame-ancestors 'none'; base-uri 'self'")))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(
                        (request, response, failure) -> response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)))
                .authorizeHttpRequests(requests -> requests
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(EndpointRequest.to(HealthEndpoint.class)).permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/demo/analytics/*", "/api/demo/search",
                                "/api/demo/repositories", "/api/demo/system").permitAll()
                        .requestMatchers(HttpMethod.GET, PUBLIC_DATA).permitAll()
                        .requestMatchers(HttpMethod.GET, PUBLIC_UI).permitAll()
                        .requestMatchers(HttpMethod.HEAD, PUBLIC_UI).permitAll()
                        .requestMatchers(EndpointRequest.to("prometheus", "metrics")).access((auth, context) ->
                                new AuthorizationDecision(matches(expectedKey, context.getRequest().getHeader("X-Admin-Key"))
                                    || matches(expectedMetricsKey, context.getRequest().getHeader("X-Metrics-Key"))))
                        .requestMatchers("/api/v1/repositories", "/api/v1/repositories/**", "/api/v1/analytics/**",
                                "/api/v1/operations", "/api/v1/operations/publication",
                                "/api/v1/demo", "/api/v1/search", "/api/v1/search/**").access((auth, context) ->
                                new AuthorizationDecision(matches(expectedKey, context.getRequest().getHeader("X-Admin-Key"))))
                        .anyRequest().denyAll())
                .build();
    }

    private static UrlBasedCorsConfigurationSource publicCors(String origins) {
        var config = new CorsConfiguration();
        config.setAllowedOrigins(Arrays.stream(origins.split(",")).map(String::strip).filter(origin -> !origin.isEmpty())
                .peek(origin -> {
                    if (!origin.matches("https://[a-zA-Z0-9.-]+(?::[0-9]{1,5})?|http://(?:localhost|127\\.0\\.0\\.1):[0-9]{1,5}")) {
                        throw new IllegalArgumentException("Public CORS origins must be explicit HTTPS or loopback origins.");
                    }
                }).toList());
        config.setAllowedMethods(List.of("GET"));
        config.setAllowCredentials(false);
        var source = new UrlBasedCorsConfigurationSource();
        for (String path : PUBLIC_DATA) source.registerCorsConfiguration(path, config);
        return source;
    }

    private static boolean matches(byte[] expected, String supplied) {
        return expected.length > 0 && supplied != null
                && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8));
    }
}
