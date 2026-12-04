package com.devdynamics.platform.analytics;

import static com.devdynamics.platform.analytics.AnalyticsQueries.COMMITS;
import static com.devdynamics.platform.analytics.AnalyticsQueries.PULLS;
import static com.devdynamics.platform.analytics.AnalyticsQueries.scope;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.devdynamics.platform.analytics.AnalyticsQueries.Filters;

@Service
class EngineeringIntelligence {
    private static final int HISTORY_SIZE = 25;
    private static final String PUBLIC_LOGIN = "c.provider = 'github' AND c.login ~* '^[a-z0-9]([a-z0-9-]{0,37}[a-z0-9])?(\\[bot\\])?$'";
    private final JdbcClient jdbc;

    EngineeringIntelligence(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    History<CommitEntry> commits(Filters filters, int offset) {
        var scoped = scope(filters, "a.committed_at", true);
        var rows = jdbc.sql("""
                SELECT r.full_name, a.sha, CASE WHEN %s THEN c.login END AS contributor, a.committed_at
                %s %s AND a.sha ~ '^[0-9a-f]{40}([0-9a-f]{24})?$'
                ORDER BY a.committed_at DESC, a.id DESC LIMIT :size OFFSET :offset
                """.formatted(PUBLIC_LOGIN, COMMITS, scoped.where()))
                .params(scoped.params()).param("size", HISTORY_SIZE + 1).param("offset", offset)
                .query(CommitEntry.class).list();
        return history(rows, offset);
    }

    History<PullEntry> pullHistory(Filters filters, int offset) {
        var scoped = scope(filters, "a.created_at", true);
        var rows = jdbc.sql("""
                SELECT r.full_name, a.number, CASE WHEN %s THEN c.login END AS contributor, a.created_at, a.merged_at,
                       CASE WHEN a.merged_at IS NOT NULL THEN 'merged' ELSE a.state END AS state
                %s %s AND a.number > 0 AND a.state IN ('open', 'closed')
                ORDER BY a.created_at DESC, a.id DESC LIMIT :size OFFSET :offset
                """.formatted(PUBLIC_LOGIN, PULLS, scoped.where()))
                .params(scoped.params()).param("size", HISTORY_SIZE + 1).param("offset", offset)
                .query(PullEntry.class).list();
        return history(rows, offset);
    }

    private static <T> History<T> history(List<T> rows, int offset) {
        return new History<>(rows.subList(0, Math.min(HISTORY_SIZE, rows.size())),
                rows.size() > HISTORY_SIZE && offset + HISTORY_SIZE <= 10000);
    }

    List<Ranking> rankings(Filters filters, int limit) {
        var commits = scope(filters, "a.committed_at", true);
        var pulls = scope(filters, "a.created_at", true);
        return jdbc.sql("""
                WITH activity AS (
                    SELECT c.id, count(*) AS commits, 0 AS pulls %s %s AND %s GROUP BY c.id
                    UNION ALL
                    SELECT c.id, 0, count(*) %s %s AND %s GROUP BY c.id
                )
                SELECT min(c.login) AS contributor, bool_or(c.bot) AS bot, sum(x.commits)::bigint AS commits,
                       sum(x.pulls)::bigint AS pull_requests
                FROM activity x JOIN contributors c ON c.id = x.id
                GROUP BY lower(c.login)
                ORDER BY sum(x.commits + x.pulls) DESC, lower(c.login) LIMIT :limit
                """.formatted(COMMITS, commits.where(), PUBLIC_LOGIN, PULLS, pulls.where(), PUBLIC_LOGIN))
                .params(commits.params()).param("limit", limit).query(Ranking.class).list();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Atlas atlas(Filters filters, LocalDate from, LocalDate through) {
        var commits = scope(filters, "a.committed_at", true);
        var opened = scope(filters, "a.created_at", true);
        var merged = scope(filters, "a.merged_at", true);
        var days = jdbc.sql("""
                WITH events AS (
                    SELECT (a.committed_at AT TIME ZONE 'UTC')::date AS day, count(*) AS commits, 0 AS opened, 0 AS merged
                    %s %s GROUP BY 1
                    UNION ALL
                    SELECT (a.created_at AT TIME ZONE 'UTC')::date, 0, count(*), 0 %s %s GROUP BY 1
                    UNION ALL
                    SELECT (a.merged_at AT TIME ZONE 'UTC')::date, 0, 0, count(*) %s %s GROUP BY 1
                )
                SELECT :from + d AS day, coalesce(sum(e.commits), 0)::bigint AS commits,
                       coalesce(sum(e.opened), 0)::bigint AS pull_requests_opened,
                       coalesce(sum(e.merged), 0)::bigint AS pull_requests_merged
                FROM generate_series(0, :days) d LEFT JOIN events e ON e.day = :from + d
                GROUP BY 1 ORDER BY 1
                """.formatted(COMMITS, commits.where(), PULLS, opened.where(), PULLS, merged.where()))
                .params(commits.params()).param("from", from).param("days", Math.toIntExact(through.toEpochDay() - from.toEpochDay()))
                .query(Day.class).list();
        return new Atlas("GitHub", from, through, days, coverage(filters.repository(), 100));
    }

    List<Relationship> relationships(Filters filters, int limit) {
        var commits = scope(filters, "a.committed_at", true);
        var pulls = scope(filters, "a.created_at", true);
        return jdbc.sql("""
                WITH activity AS (
                    SELECT a.repository_id, a.contributor_id, count(*) AS commits, 0 AS pulls
                    %s %s AND c.provider = 'github' GROUP BY 1, 2
                    UNION ALL
                    SELECT a.repository_id, a.contributor_id, 0, count(*)
                    %s %s AND c.provider = 'github' GROUP BY 1, 2
                )
                SELECT 'github:repo:' || r.external_id AS repository_node,
                       'github:contributor:' || c.external_id AS contributor_node,
                       'github:edge:' || r.external_id || ':' || c.external_id AS edge_id,
                       r.full_name AS repository, c.login AS contributor, c.bot,
                       sum(x.commits)::bigint AS commits, sum(x.pulls)::bigint AS pull_requests
                FROM activity x JOIN tracked_repositories r ON r.id = x.repository_id
                JOIN contributors c ON c.id = x.contributor_id
                GROUP BY r.id, c.id
                ORDER BY sum(x.commits + x.pulls) DESC, r.id, c.id LIMIT :limit
                """.formatted(COMMITS, commits.where(), PULLS, pulls.where()))
                .params(commits.params()).param("limit", limit).query(Relationship.class).list();
    }

    List<PullCohort> pulls(Filters filters, int limit) {
        var scoped = scope(filters, "a.created_at", true);
        return jdbc.sql("""
                WITH cohort AS (
                    SELECT r.full_name, a.state, a.merged_at,
                           CASE WHEN a.merged_at >= a.created_at
                                THEN extract(epoch FROM a.merged_at - a.created_at) / 3600 END AS hours,
                           CASE WHEN a.state = 'open' AND a.merged_at IS NULL AND a.created_at <= statement_timestamp()
                                THEN extract(epoch FROM statement_timestamp() - a.created_at) / 3600 END AS age
                    %s %s
                )
                SELECT full_name, count(*) FILTER (WHERE state = 'open' AND merged_at IS NULL) AS open,
                       count(*) FILTER (WHERE merged_at IS NOT NULL) AS merged,
                       count(*) FILTER (WHERE state = 'closed' AND merged_at IS NULL) AS closed,
                       max(age) AS oldest_open_hours,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY age) AS median_open_hours,
                       percentile_cont(0.5) WITHIN GROUP (ORDER BY hours) AS median_merge_hours,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY hours) AS p95_merge_hours,
                       count(*) FILTER (WHERE hours < 24) AS merged_under_one_day,
                       count(*) FILTER (WHERE hours >= 24 AND hours < 72) AS merged_one_to_three_days,
                       count(*) FILTER (WHERE hours >= 72 AND hours < 168) AS merged_three_to_seven_days,
                       count(*) FILTER (WHERE hours >= 168) AS merged_at_least_seven_days
                FROM cohort GROUP BY full_name ORDER BY count(*) DESC, full_name LIMIT :limit
                """.formatted(PULLS, scoped.where())).params(scoped.params()).param("limit", limit)
                .query(PullCohort.class).list();
    }

    List<Coverage> coverage(String repository, int limit) {
        String constraint = repository == null || repository.isBlank() ? "" : " WHERE p.full_name = :repository";
        var statement = jdbc.sql("""
                SELECT p.full_name, 'https://github.com/' || p.full_name AS url, p.public_verified_at,
                       p.public_verified_at + interval '30 minutes' AS publication_expires_at,
                       sync.last_successful_sync, sync.commits_covered_through, sync.pulls_covered_through,
                       c.first_observed_commit, c.last_observed_commit, pr.first_observed_pull, pr.last_observed_pull
                FROM (SELECT * FROM public_github_repositories p %s ORDER BY full_name LIMIT :limit) p
                CROSS JOIN LATERAL (
                    SELECT max(completed_at) FILTER (WHERE status = 'SUCCEEDED') AS last_successful_sync,
                           max(window_end) FILTER (WHERE commits_completed_at IS NOT NULL) AS commits_covered_through,
                           max(window_end) FILTER (WHERE pulls_completed_at IS NOT NULL) AS pulls_covered_through
                    FROM sync_runs WHERE repository_id = p.id AND publication_epoch = p.publication_epoch
                ) sync
                CROSS JOIN LATERAL (
                    SELECT min(committed_at) AS first_observed_commit, max(committed_at) AS last_observed_commit
                    FROM commits WHERE repository_id = p.id AND publication_epoch = p.publication_epoch
                ) c
                CROSS JOIN LATERAL (
                    SELECT min(created_at) AS first_observed_pull, max(created_at) AS last_observed_pull
                    FROM pull_requests WHERE repository_id = p.id AND publication_epoch = p.publication_epoch
                ) pr ORDER BY p.full_name
                """.formatted(constraint)).param("limit", limit);
        if (!constraint.isEmpty()) statement.param("repository", repository.strip().toLowerCase(java.util.Locale.ROOT));
        return statement.query(Coverage.class).list();
    }

    record Atlas(String source, LocalDate from, LocalDate through, List<Day> days, List<Coverage> repositories) {}
    record History<T>(List<T> items, boolean hasNext) {}
    record CommitEntry(String fullName, String sha, String contributor, OffsetDateTime committedAt) {}
    record PullEntry(String fullName, int number, String contributor, OffsetDateTime createdAt, OffsetDateTime mergedAt,
                     String state) {}
    record Ranking(String contributor, boolean bot, long commits, long pullRequests) {}
    record Day(LocalDate day, long commits, long pullRequestsOpened, long pullRequestsMerged) {}
    record Relationship(String repositoryNode, String contributorNode, String edgeId, String repository,
                        String contributor, boolean bot, long commits, long pullRequests) {}
    record PullCohort(String fullName, long open, long merged, long closed, Double oldestOpenHours, Double medianOpenHours,
                      Double medianMergeHours, Double p95MergeHours, long mergedUnderOneDay, long mergedOneToThreeDays,
                      long mergedThreeToSevenDays, long mergedAtLeastSevenDays) {}
    record Coverage(String fullName, String url, OffsetDateTime publicVerifiedAt, OffsetDateTime publicationExpiresAt,
                    OffsetDateTime lastSuccessfulSync, OffsetDateTime commitsCoveredThrough, OffsetDateTime pullsCoveredThrough,
                    OffsetDateTime firstObservedCommit, OffsetDateTime lastObservedCommit, OffsetDateTime firstObservedPull,
                    OffsetDateTime lastObservedPull) {}
}
