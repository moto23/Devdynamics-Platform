package com.devdynamics.platform.sync;

import java.time.Instant;
import java.time.OffsetDateTime;

import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

@Component
class GitHubQuota {
    private final JdbcClient jdbc;
    private final Counter anonymous;
    private final Counter authenticated;

    GitHubQuota(JdbcClient jdbc) {
        this(jdbc, null);
    }

    @Autowired
    GitHubQuota(JdbcClient jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        anonymous = registry == null ? null : registry.counter("devdynamics.github.requests", "scope", "anonymous");
        authenticated = registry == null ? null : registry.counter("devdynamics.github.requests", "scope", "authenticated");
    }

    void sent(boolean withCredential) {
        Counter count = withCredential ? authenticated : anonymous;
        if (count != null) count.increment();
    }

    // All production callers hold the worker advisory lock for the entire step.
    void reserve(boolean authenticated, boolean visibility) {
        String scope = scope(authenticated);
        jdbc.sql("""
                INSERT INTO github_core_budget (credential_scope, remaining, reset_at)
                VALUES (:scope, 60, now() + interval '1 hour')
                ON CONFLICT (credential_scope) DO UPDATE SET remaining = excluded.remaining, reset_at = excluded.reset_at
                WHERE github_core_budget.reset_at <= now()
                """).param("scope", scope).update();
        int reserve = authenticated || visibility ? 0 : jdbc.sql("""
                SELECT CASE WHEN count(*) = 0 THEN 0 ELSE least(48, 2 + count(*) * 3)::integer END
                FROM tracked_repositories WHERE active AND publication_approved AND provider = 'github'
                """).query(Integer.class).single();
        int granted = jdbc.sql("""
                UPDATE github_core_budget SET remaining = remaining - 1
                WHERE credential_scope = :scope AND remaining > :reserve
                """).param("scope", scope).param("reserve", reserve).update();
        if (granted == 0) {
            var reset = jdbc.sql("SELECT reset_at FROM github_core_budget WHERE credential_scope = :scope")
                    .param("scope", scope).query(OffsetDateTime.class).single();
            throw new Deferred(reset.toInstant());
        }
    }

    void observe(boolean authenticated, HttpHeaders headers) {
        if (headers == null || !"core".equalsIgnoreCase(headers.getFirst("X-RateLimit-Resource"))) return;
        try {
            int remaining = Integer.parseInt(headers.getFirst("X-RateLimit-Remaining"));
            var reset = Instant.ofEpochSecond(Long.parseLong(headers.getFirst("X-RateLimit-Reset")));
            if (remaining < 0 || !reset.isAfter(Instant.now())) return;
            jdbc.sql("""
                    UPDATE github_core_budget SET remaining = :remaining, reset_at = :reset
                    WHERE credential_scope = :scope
                    """).param("remaining", remaining).param("reset", SyncStore.timestamp(reset.plusSeconds(1)))
                    .param("scope", scope(authenticated)).update();
        } catch (NumberFormatException | java.time.DateTimeException invalid) {
            // Keep the conservative local reservation when GitHub omits usable headers.
        }
    }

    private static String scope(boolean authenticated) {
        return authenticated ? "authenticated" : "anonymous";
    }

    static final class Deferred extends RuntimeException {
        final Instant retryAt;
        Deferred(Instant retryAt) {
            super("Shared GitHub request reserve reached.");
            this.retryAt = retryAt;
        }
    }
}
