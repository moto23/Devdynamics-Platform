package com.devdynamics.platform.operator;

import java.time.Instant;

import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;

@RestController
class OperatorSessionController {
    private final OperatorSecurity security;

    OperatorSessionController(OperatorSecurity security) {
        this.security = security;
    }

    @GetMapping("/operator/session")
    Session status(HttpServletRequest request, Authentication authentication) {
        boolean signedIn = authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_OPERATOR".equals(authority.getAuthority()));
        CsrfToken csrf = (CsrfToken) request.getAttribute(CsrfToken.class.getName());
        var session = request.getSession(false);
        Instant deadline = signedIn && session != null && session.getAttribute(OperatorSecurity.LOGIN_TIME) instanceof Instant login
                ? login.plus(OperatorSecurity.MAX_AGE) : null;
        return security.enabled() ? new Session(true, signedIn, csrf.getHeaderName(), csrf.getToken(),
                signedIn && session != null ? session.getMaxInactiveInterval() : 0, deadline)
                : new Session(false, false, null, null, 0, null);
    }

    record Session(boolean enabled, boolean authenticated, String csrfHeader, String csrfToken,
                   int idleSeconds, Instant absoluteExpiresAt) {}
}
