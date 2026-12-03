package com.devdynamics.platform.operator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Configuration(proxyBeanMethods = false)
class OperatorSecurity {
    static final String LOGIN_TIME = OperatorSecurity.class.getName() + ".loginTime";
    static final int IDLE_SECONDS = 20 * 60;
    static final Duration MAX_AGE = Duration.ofHours(8);
    private static final Pattern BCRYPT = Pattern.compile("\\$2[aby]\\$1[0-4]\\$[./A-Za-z0-9]{53}");
    private final String hash;
    private final boolean secureCookie;
    private final OperatorAudit audit;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
    private final LoginWindow attempts = new LoginWindow();

    OperatorSecurity(@Value("${DEVDYNAMICS_OPERATOR_PASSWORD_HASH:}") String hash,
                     @Value("${server.servlet.session.cookie.secure:true}") boolean secureCookie, OperatorAudit audit) {
        if (!hash.isEmpty() && !BCRYPT.matcher(hash).matches()) {
            throw new IllegalStateException("The operator password hash must be bcrypt with cost 10 to 14.");
        }
        this.hash = hash;
        this.secureCookie = secureCookie;
        this.audit = audit;
    }

    boolean enabled() {
        return !hash.isEmpty();
    }

    @Bean
    AuthenticationManager operatorAuthenticationManager() {
        return authentication -> {
            Instant now = Instant.now();
            int attempt = attempts.reserve(now);
            if (attempt > 5) {
                throw new Throttled(attempt == 6, attempts.retryAfter(now));
            }
            String password = String.valueOf(authentication.getCredentials());
            if (!enabled() || !"operator".equals(authentication.getName()) || password.length() > 72
                    || password.getBytes(StandardCharsets.UTF_8).length > 72
                    || !passwordEncoder.matches(password, hash)) {
                throw new BadCredentialsException("Sign-in rejected.");
            }
            return UsernamePasswordAuthenticationToken.authenticated("operator", null,
                    List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")));
        };
    }

    @Bean
    @Order(1)
    SecurityFilterChain operatorChain(HttpSecurity http, AuthenticationManager operatorAuthenticationManager) throws Exception {
        return http.securityMatcher("/operator", "/operator/**")
                .authenticationManager(operatorAuthenticationManager)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionFixation(fixation -> fixation.changeSessionId()))
                .addFilterBefore(new AbsoluteSessionExpiry(), CsrfFilter.class)
                .headers(headers -> headers.contentSecurityPolicy(policy -> policy.policyDirectives(
                        "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; "
                                + "form-action 'self'; frame-ancestors 'none'; base-uri 'self'")))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.GET, "/operator", "/operator/session").permitAll()
                        .requestMatchers(HttpMethod.POST, "/operator/login").permitAll()
                        .requestMatchers("/operator/api/**", "/operator/logout").hasRole("OPERATOR")
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, failure) ->
                        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)))
                .formLogin(form -> form.loginPage("/operator").loginProcessingUrl("/operator/login")
                        .successHandler((request, response, authentication) -> {
                            try {
                                record(OperatorAudit.Action.SIGN_IN, OperatorAudit.Outcome.SUCCEEDED);
                            } catch (DataAccessException unavailable) {
                                new SecurityContextLogoutHandler().logout(request, response, authentication);
                                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                                return;
                            }
                            var session = request.getSession();
                            session.setAttribute(LOGIN_TIME, Instant.now());
                            session.setMaxInactiveInterval(IDLE_SECONDS);
                            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                        })
                        .failureHandler((request, response, failure) -> {
                            if (failure instanceof Throttled throttle) {
                                if (throttle.audit) record(OperatorAudit.Action.SIGN_IN, OperatorAudit.Outcome.THROTTLED);
                                response.setHeader(HttpHeaders.RETRY_AFTER, Integer.toString(throttle.retryAfter));
                                response.setStatus(429);
                            } else {
                                record(OperatorAudit.Action.SIGN_IN, OperatorAudit.Outcome.REJECTED);
                                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            }
                        }))
                .logout(logout -> logout.logoutUrl("/operator/logout").logoutSuccessHandler((request, response, authentication) -> {
                    if (authentication != null) record(OperatorAudit.Action.SIGN_OUT, OperatorAudit.Outcome.SUCCEEDED);
                    response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from("DD_OPERATOR", "").path("/operator")
                            .maxAge(Duration.ZERO).httpOnly(true).secure(secureCookie).sameSite("Strict").build().toString());
                    response.setStatus(HttpServletResponse.SC_NO_CONTENT);
                }))
                .build();
    }

    private void record(OperatorAudit.Action action, OperatorAudit.Outcome outcome) {
        audit.record(OperatorAudit.Actor.OPERATOR, action, outcome, null);
    }

    static final class LoginWindow {
        private Instant expires = Instant.EPOCH;
        private int attempts;

        synchronized int reserve(Instant now) {
            if (!now.isBefore(expires)) {
                expires = now.plusSeconds(60);
                attempts = 0;
            }
            if (attempts < 7) attempts++;
            return attempts;
        }

        synchronized int retryAfter(Instant now) {
            return Math.max(1, (int) Duration.between(now, expires).toSeconds() + 1);
        }
    }

    static final class AbsoluteSessionExpiry extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            var session = request.getSession(false);
            if (session != null && session.getAttribute(LOGIN_TIME) instanceof Instant login
                    && !Instant.now().isBefore(login.plus(MAX_AGE))) {
                SecurityContextHolder.clearContext();
                session.invalidate();
            }
            chain.doFilter(request, response);
        }
    }

    private static final class Throttled extends BadCredentialsException {
        private final boolean audit;
        private final int retryAfter;

        Throttled(boolean audit, int retryAfter) {
            super("Sign-in temporarily limited.");
            this.audit = audit;
            this.retryAfter = retryAfter;
        }
    }
}
