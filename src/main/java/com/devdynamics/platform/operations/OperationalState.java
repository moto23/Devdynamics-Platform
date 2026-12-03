package com.devdynamics.platform.operations;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.function.ToDoubleFunction;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

@Component
class OperationalState {
    private final JdbcClient jdbc;
    private final boolean scheduling;
    private final boolean publicationExpected;
    private final Instant initializedAt = Instant.now();
    private State state;
    private long sampledAt;

    OperationalState(JdbcClient jdbc, MeterRegistry meters,
                     @Value("${devdynamics.sync.enabled:true}") boolean workerEnabled,
                     @Value("${DEVDYNAMICS_SCHEDULE_ENABLED:false}") boolean scheduleEnabled,
                     @Value("${DEVDYNAMICS_PUBLICATION_EXPECTED:false}") boolean publicationExpected) {
        this.jdbc = jdbc;
        scheduling = workerEnabled && scheduleEnabled;
        this.publicationExpected = publicationExpected;
        gauge(meters, "sync.queue.depth", State::depth);
        gauge(meters, "sync.queue.paused", State::paused);
        gauge(meters, "sync.queue.oldest.seconds", State::oldest);
        gauge(meters, "sync.recent.terminal.failures", State::recentFailures);
        gauge(meters, "sync.success.timestamp.seconds", s -> epoch(s.lastSuccess()));
        gauge(meters, "sync.authoritative.timestamp.seconds", s -> epoch(s.authoritative()));
        gauge(meters, "sync.provisional.timestamp.seconds", s -> epoch(s.provisional()));
        gauge(meters, "github.quota.remaining", s -> value(s.anonymousRemaining()), "scope", "anonymous");
        gauge(meters, "github.quota.remaining", s -> value(s.authenticatedRemaining()), "scope", "authenticated");
        gauge(meters, "publication.overdue", s -> publicationExpected && (s.overdue()
                || s.outcome() == null && Instant.now().isAfter(initializedAt.plusSeconds(1800))) ? 1 : 0);
        gauge(meters, "publication.failure", s -> publicationExpected && s.outcome() == Outcome.FAILED ? 1 : 0);
        gauge(meters, "publication.expiry.timestamp.seconds", s -> epoch(s.expiresAt()));
        gauge(meters, "publication.observed.timestamp.seconds", s -> epoch(s.recordedAt()));
        gauge(meters, "publication.expected", ignored -> publicationExpected ? 1 : 0);
        gauge(meters, "sync.schedule.enabled", ignored -> scheduling ? 1 : 0);
    }

    private void gauge(MeterRegistry meters, String name, ToDoubleFunction<State> measure, String... tags) {
        Gauge.builder("devdynamics." + name, this, self -> {
            var sample = self.sample();
            return sample == null ? Double.NaN : measure.applyAsDouble(sample);
        }).tags(tags).register(meters);
    }

    synchronized State sample() {
        long now = System.nanoTime();
        if (sampledAt == 0 || now - sampledAt >= 5_000_000_000L) {
            try {
                state = jdbc.sql("""
                        WITH queue AS (
                            SELECT count(*) AS depth,
                                   count(*) FILTER (WHERE status IN ('PAUSED', 'RATE_LIMITED')) AS paused,
                                   coalesce(extract(epoch FROM now() - min(queued_at)), 0) AS oldest
                            FROM sync_runs WHERE completed_at IS NULL
                        ), history AS (
                            SELECT max(completed_at) FILTER (WHERE status = 'SUCCEEDED') AS last_success,
                                   count(*) FILTER (WHERE status = 'FAILED' AND completed_at >= now() - interval '5 minutes')
                                       AS recent_failures,
                                   max(provisional_observed_at) AS provisional
                            FROM sync_runs WHERE completed_at IS NOT NULL
                        )
                        SELECT queue.*, history.*,
                               (SELECT max(pulls_synced_through) FROM tracked_repositories WHERE active AND provider = 'github')
                                   AS authoritative,
                               (SELECT remaining FROM github_core_budget WHERE credential_scope = 'anonymous' AND reset_at > now())
                                   AS anonymous_remaining,
                               (SELECT remaining FROM github_core_budget WHERE credential_scope = 'authenticated' AND reset_at > now())
                                   AS authenticated_remaining,
                               p.outcome, p.recorded_at, p.expires_at,
                               coalesce(p.outcome = 'PUBLISHED' AND p.expires_at <= now(), false) AS overdue
                        FROM queue CROSS JOIN history LEFT JOIN publication_observation p ON p.id = 1
                        """).query(State.class).single();
            } catch (DataAccessException unavailable) {
                state = null;
            }
            sampledAt = now;
        }
        return state;
    }

    PublicHealth publicSummary() {
        return jdbc.sql("""
                SELECT count(*) AS eligible_repositories, max(r.last_success) AS last_success
                FROM public_github_repositories p CROSS JOIN LATERAL (
                    SELECT max(completed_at) AS last_success FROM sync_runs
                    WHERE repository_id = p.id AND publication_epoch = p.publication_epoch AND status = 'SUCCEEDED'
                ) r
                """).query(PublicHealth.class).single();
    }

    synchronized void observe(Outcome outcome, Instant expiry) {
        Instant now = Instant.now();
        if (outcome == null || (outcome == Outcome.PUBLISHED
                ? expiry == null || !expiry.isAfter(now) || expiry.isAfter(now.plusSeconds(1800)) : expiry != null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A published observation requires a current expiry within 30 minutes.");
        }
        jdbc.sql("""
                INSERT INTO publication_observation (id, outcome, recorded_at, expires_at)
                VALUES (1, :outcome, clock_timestamp(), :expires)
                ON CONFLICT (id) DO UPDATE SET outcome = excluded.outcome,
                    recorded_at = excluded.recorded_at, expires_at = excluded.expires_at
                """).param("outcome", outcome.name()).param("expires", expiry == null ? null : expiry.atOffset(ZoneOffset.UTC))
                .update();
        sampledAt = 0;
    }

    boolean scheduling() { return scheduling; }
    boolean publicationExpected() { return publicationExpected; }
    private static double epoch(OffsetDateTime value) { return value == null ? Double.NaN : value.toEpochSecond(); }
    private static double value(Integer value) { return value == null ? Double.NaN : value; }

    enum Outcome { PUBLISHED, FAILED, WITHDRAWN }
    record State(long depth, long paused, double oldest, OffsetDateTime lastSuccess, long recentFailures,
                 OffsetDateTime provisional, OffsetDateTime authoritative, Integer anonymousRemaining,
                 Integer authenticatedRemaining, Outcome outcome, OffsetDateTime recordedAt, OffsetDateTime expiresAt,
                 boolean overdue) {}
    record PublicHealth(long eligibleRepositories, OffsetDateTime lastSuccess) {}
}
