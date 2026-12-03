package com.devdynamics.platform.analytics;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

@Service
public class PublicSnapshot {
    static final int MAX_BYTES = 512 * 1024;
    static final int MAX_REPOSITORIES = 12;
    static final int DAYS = 366;
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public PublicSnapshot(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public byte[] export() {
        Instant generated = jdbc.sql("SELECT now()").query(OffsetDateTime.class).single().toInstant();
        LocalDate start = LocalDate.ofInstant(generated, java.time.ZoneOffset.UTC).minusDays(DAYS - 1);
        var candidates = jdbc.sql("""
                SELECT p.id, p.publication_epoch, p.full_name,
                       p.public_verified_at + interval '30 minutes' AS verified_until, sync.last_successful_at
                FROM public_github_repositories p
                CROSS JOIN LATERAL (
                    SELECT max(completed_at) AS last_successful_at FROM sync_runs
                    WHERE repository_id = p.id AND publication_epoch = p.publication_epoch
                      AND status = 'SUCCEEDED'
                ) sync
                WHERE sync.last_successful_at IS NOT NULL
                ORDER BY p.full_name LIMIT :limit
                """).param("limit", MAX_REPOSITORIES + 1).query(Candidate.class).list();
        if (candidates.size() > MAX_REPOSITORIES) {
            throw new SnapshotLimit("Snapshot repository limit exceeded.");
        }
        var repositories = new ArrayList<Repository>();
        Instant expires = generated.plusSeconds(1800);
        for (Candidate repo : candidates) {
            var params = java.util.Map.of("id", repo.id(), "epoch", repo.publicationEpoch(),
                    "start", start.atStartOfDay().atOffset(java.time.ZoneOffset.UTC),
                    "end", generated.atOffset(java.time.ZoneOffset.UTC));
            var totals = jdbc.sql(TOTALS).params(params).query(Totals.class).single();
            var daily = jdbc.sql(DAILY).params(params).query(Day.class).list();
            repositories.add(new Repository(repo.fullName(), "https://github.com/" + repo.fullName(),
                    repo.lastSuccessfulAt(), totals, daily));
            if (repo.verifiedUntil().toInstant().isBefore(expires)) {
                expires = repo.verifiedUntil().toInstant();
            }
        }
        try {
            byte[] bytes = json.writeValueAsBytes(new Payload(1, UUID.randomUUID().toString(), "GitHub",
                    generated, expires, start, List.copyOf(repositories)));
            if (bytes.length > MAX_BYTES) {
                throw new SnapshotLimit("Snapshot size limit exceeded.");
            }
            return bytes;
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Snapshot encoding failed.", failure);
        }
    }

    private static final String TOTALS = """
            WITH commit_scope AS (
                SELECT committed_at, contributor_id FROM commits
                WHERE repository_id = :id AND publication_epoch = :epoch AND committed_at BETWEEN :start AND :end
            ), pull_scope AS (
                SELECT created_at, merged_at, state, contributor_id FROM pull_requests
                WHERE repository_id = :id AND publication_epoch = :epoch AND created_at BETWEEN :start AND :end
            ), cycles AS (
                SELECT extract(epoch FROM merged_at - created_at) / 3600 AS hours
                FROM pull_requests WHERE repository_id = :id AND publication_epoch = :epoch
                  AND merged_at BETWEEN :start AND :end AND merged_at >= created_at
            ), people AS (
                SELECT contributor_id FROM commit_scope WHERE contributor_id IS NOT NULL
                UNION SELECT contributor_id FROM pull_scope WHERE contributor_id IS NOT NULL
            )
            SELECT (SELECT count(*) FROM commit_scope) AS commits,
                   (SELECT count(*) FROM pull_scope) AS pull_requests,
                   (SELECT count(*) FROM pull_scope WHERE state = 'open') AS open_pull_requests,
                   (SELECT count(*) FROM people) AS contributors,
                   (SELECT count(DISTINCT contributor_id) FROM commit_scope) AS commit_contributors,
                   (SELECT count(DISTINCT contributor_id) FROM pull_scope) AS pull_contributors,
                   (SELECT min(committed_at) FROM commit_scope) AS first_commit,
                   (SELECT max(committed_at) FROM commit_scope) AS last_commit,
                   (SELECT min(created_at) FROM pull_scope) AS first_pull,
                   (SELECT max(created_at) FROM pull_scope) AS last_pull,
                   count(*) AS merged_pull_requests,
                   round(avg(hours), 2) AS average_cycle_hours,
                   round(percentile_cont(0.5) WITHIN GROUP (ORDER BY hours)::numeric, 2) AS median_cycle_hours,
                   round(percentile_cont(0.95) WITHIN GROUP (ORDER BY hours)::numeric, 2) AS p95_cycle_hours
            FROM cycles
            """;

    private static final String DAILY = """
            WITH events AS (
                SELECT (committed_at AT TIME ZONE 'UTC')::date AS date, count(*) AS commits, 0 AS opened, 0 AS merged
                FROM commits WHERE repository_id = :id AND publication_epoch = :epoch AND committed_at BETWEEN :start AND :end
                GROUP BY 1
                UNION ALL
                SELECT (created_at AT TIME ZONE 'UTC')::date, 0, count(*), 0
                FROM pull_requests WHERE repository_id = :id AND publication_epoch = :epoch AND created_at BETWEEN :start AND :end
                GROUP BY 1
                UNION ALL
                SELECT (merged_at AT TIME ZONE 'UTC')::date, 0, 0, count(*)
                FROM pull_requests WHERE repository_id = :id AND publication_epoch = :epoch
                  AND merged_at BETWEEN :start AND :end AND merged_at >= created_at
                GROUP BY 1
            )
            SELECT date, sum(commits)::bigint AS commits, sum(opened)::bigint AS opened, sum(merged)::bigint AS merged
            FROM events GROUP BY date ORDER BY date
            """;

    record Candidate(long id, long publicationEpoch, String fullName, OffsetDateTime verifiedUntil,
                     OffsetDateTime lastSuccessfulAt) {}
    record Payload(int schemaVersion, String id, String source, Instant generatedAt, Instant expiresAt,
                   LocalDate coverageStart, List<Repository> repositories) {}
    record Repository(String fullName, String url, OffsetDateTime lastSuccessfulSyncAt, Totals totals, List<Day> days) {}
    record Totals(long commits, long pullRequests, long openPullRequests, long contributors, long commitContributors,
                  long pullContributors, OffsetDateTime firstCommit, OffsetDateTime lastCommit,
                  OffsetDateTime firstPull, OffsetDateTime lastPull, long mergedPullRequests,
                  Double averageCycleHours, Double medianCycleHours, Double p95CycleHours) {}
    record Day(LocalDate date, long commits, long opened, long merged) {}
    static class SnapshotLimit extends RuntimeException {
        SnapshotLimit(String message) { super(message); }
    }
}
