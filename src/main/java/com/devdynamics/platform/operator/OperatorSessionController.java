package com.devdynamics.platform.operator;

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
        return security.enabled() ? new Session(true, signedIn, csrf.getHeaderName(), csrf.getToken())
                : new Session(false, false, null, null);
    }

    record Session(boolean enabled, boolean authenticated, String csrfHeader, String csrfToken) {}
}
