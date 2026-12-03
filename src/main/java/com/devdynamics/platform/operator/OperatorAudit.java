package com.devdynamics.platform.operator;

import java.util.Map;

import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
public class OperatorAudit {
    enum Actor { OPERATOR, MACHINE }
    enum Outcome { SUCCEEDED, REJECTED, THROTTLED }
    enum Action {
        SIGN_IN, SIGN_OUT, REGISTER, EDIT, SCHEDULE_SETTINGS, ACTIVATE, REMOVE,
        BACKFILL_SETTINGS, PUBLICATION_APPROVAL, PUBLICATION_REVOCATION, SYNC, BACKFILL, PAUSE, RESUME
    }

    private final JdbcClient jdbc;

    OperatorAudit(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void record(Actor actor, Action action, Outcome outcome, Long repository) {
        jdbc.sql("""
                INSERT INTO operator_audit_events (actor, action, outcome, repository_id)
                VALUES (:actor, :action, :outcome, :repository)
                """).param("actor", actor.name()).param("action", action.name()).param("outcome", outcome.name())
                .param("repository", repository, java.sql.Types.BIGINT).update();
    }

    public void publication(boolean browser, long id, boolean approved) {
        record(browser ? Actor.OPERATOR : Actor.MACHINE,
                approved ? Action.PUBLICATION_APPROVAL : Action.PUBLICATION_REVOCATION, Outcome.SUCCEEDED, id);
    }

    public void scheduleChanged(boolean browser, long id) {
        record(browser ? Actor.OPERATOR : Actor.MACHINE, Action.SCHEDULE_SETTINGS, Outcome.SUCCEEDED, id);
    }
}

@Configuration(proxyBeanMethods = false)
class MutationAuditConfig implements WebMvcConfigurer {
    private final OperatorAudit audit;

    MutationAuditConfig(OperatorAudit audit) {
        this.audit = audit;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new HandlerInterceptor() {
            @Override
            public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                                        Exception failure) {
                if (failure != null || response.getStatus() >= 300
                        || !(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE) instanceof String path)) {
                    return;
                }
                boolean browser = path.startsWith("/operator/api/");
                String prefix = browser ? "/operator/api/repositories" : "/api/v1/repositories";
                if (!path.startsWith(prefix)) return;
                String suffix = path.substring(prefix.length());
                OperatorAudit.Action action = switch (request.getMethod() + " " + suffix.replace("{repositoryId}", "{id}")) {
                    case "POST " -> OperatorAudit.Action.REGISTER;
                    case "PUT /{id}" -> OperatorAudit.Action.EDIT;
                    case "PATCH /{id}/activation" -> OperatorAudit.Action.ACTIVATE;
                    case "DELETE /{id}" -> OperatorAudit.Action.REMOVE;
                    case "PUT /{id}/sync/policy" -> OperatorAudit.Action.BACKFILL_SETTINGS;
                    case "POST /{id}/sync" -> OperatorAudit.Action.SYNC;
                    case "POST /{id}/sync/recent" -> OperatorAudit.Action.SYNC;
                    case "POST /{id}/sync/backfill" -> OperatorAudit.Action.BACKFILL;
                    case "POST /{id}/sync/pause" -> OperatorAudit.Action.PAUSE;
                    case "POST /{id}/sync/resume" -> OperatorAudit.Action.RESUME;
                    default -> null;
                };
                if (action != null) {
                    var variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> map
                            ? map : Map.of();
                    Object value = variables.containsKey("id") ? variables.get("id") : variables.get("repositoryId");
                    Long repositoryId = value == null ? null : Long.valueOf(value.toString());
                    if (action == OperatorAudit.Action.REGISTER) {
                        String location = response.getHeader("Location");
                        if (location != null && location.startsWith(prefix + "/")) {
                            repositoryId = Long.valueOf(location.substring(prefix.length() + 1));
                        }
                    }
                    var actor = browser ? OperatorAudit.Actor.OPERATOR : OperatorAudit.Actor.MACHINE;
                    audit.record(actor, action, OperatorAudit.Outcome.SUCCEEDED, repositoryId);
                }
            }
        }).addPathPatterns("/operator/api/repositories", "/operator/api/repositories/**",
                "/api/v1/repositories", "/api/v1/repositories/**");
    }
}
