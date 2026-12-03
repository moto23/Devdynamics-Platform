package com.devdynamics.platform.analytics;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

@Repository
class AnalyticsQueries {
    private static final String HOURS = "extract(epoch FROM a.merged_at - a.created_at) / 3600";
    private static final String COMMITS = """
             FROM commits a JOIN tracked_repositories r ON r.id = a.repository_id
             LEFT JOIN contributors c ON c.id = a.contributor_id
            """;
    private static final String PULLS = """
             FROM pull_requests a JOIN tracked_repositories r ON r.id = a.repository_id
             LEFT JOIN contributors c ON c.id = a.contributor_id
            """;
    private final JdbcClient jdbc;

    AnalyticsQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Summary summary(Filters filters) {
        return summary(filters, false);
    }

    Summary summary(Filters filters, boolean publicOnly) {
        Scope commits = scope(filters, "a.committed_at", publicOnly);
        // The legacy PR totals are repository/contributor scoped, even when cycle time is date scoped.
        Scope pulls = scope(filters, publicOnly ? "a.created_at" : null, publicOnly);
        Scope merges = scope(filters, "a.merged_at", publicOnly);
        return query("""
                WITH commit_totals AS (
                    SELECT count(*) AS total_commits, count(DISTINCT a.contributor_id) AS contributor_count,
                           count(DISTINCT a.repository_id) AS repository_count
                    %s %s
                ), pull_totals AS (
                    SELECT count(*) AS total_pull_requests,
                           count(*) FILTER (WHERE a.merged_at IS NOT NULL) AS merged_pull_requests,
                           count(*) FILTER (WHERE a.state = 'open') AS open_pull_requests
                    %s %s
                ), cycles AS (
                    SELECT %s AS hours %s %s AND a.merged_at IS NOT NULL
                ), cycle_stats AS (
                    SELECT coalesce(round(avg(hours), 2), 0) AS avg_pr_cycle_hours,
                           coalesce(round((percentile_cont(0.5) WITHIN GROUP (ORDER BY hours))::numeric, 2), 0)
                               AS median_pr_cycle_hours,
                           coalesce(round((percentile_cont(0.95) WITHIN GROUP (ORDER BY hours))::numeric, 2), 0)
                               AS p95_pr_cycle_hours
                    FROM cycles
                )
                SELECT * FROM commit_totals CROSS JOIN pull_totals CROSS JOIN cycle_stats
                """.formatted(COMMITS, commits.where(), PULLS, pulls.where(), HOURS, PULLS, merges.where()), commits)
                .query(Summary.class).single();
    }

    List<CommitTrend> commitTrends(Filters filters) {
        return commitTrends(filters, false);
    }

    List<CommitTrend> commitTrends(Filters filters, boolean publicOnly) {
        Scope scope = scope(filters, "a.committed_at", publicOnly);
        return query("SELECT (a.committed_at AT TIME ZONE 'UTC')::date AS date, count(*) AS commits"
                + COMMITS + scope.where() + " GROUP BY 1 ORDER BY 1", scope).query(CommitTrend.class).list();
    }

    List<PrCycle> prCycle(Filters filters) {
        return prCycle(filters, false);
    }

    List<PrCycle> prCycle(Filters filters, boolean publicOnly) {
        Scope scope = scope(filters, "a.merged_at", publicOnly);
        return query("SELECT (a.merged_at AT TIME ZONE 'UTC')::date AS date, round(avg(" + HOURS
                + "), 2) AS avg_hours, count(*) AS merged_count" + PULLS + scope.where()
                + " AND a.merged_at IS NOT NULL GROUP BY 1 ORDER BY 1", scope).query(PrCycle.class).list();
    }

    Connection<ContributorStats> contributors(Filters filters, String search, String sortBy, boolean descending,
                                               String after, int first) {
        Scope commits = scope(filters, "a.committed_at");
        Scope pulls = scope(filters, null);
        String sort = switch (sortBy) {
            case "commits" -> "x.commits";
            case "repositories" -> "x.repository_count";
            case "lastActivity" -> "x.last_activity_utc";
            case "score" -> "score";
            default -> throw badRequest("Unknown contributor sort.");
        };
        int offset = offset(after);
        var params = new HashMap<>(commits.params());
        params.put("search", search == null ? "" : search.strip().toLowerCase(Locale.ROOT));
        params.put("first", first + 1);
        params.put("offset", offset);
        var rows = jdbc.sql("""
                WITH commit_stats AS (
                    SELECT a.contributor_id, count(*) AS commits, count(DISTINCT a.repository_id) AS repository_count,
                           min(a.committed_at) AS first_activity_utc, max(a.committed_at) AS last_activity_utc
                    %s %s AND a.contributor_id IS NOT NULL GROUP BY a.contributor_id
                ), pr_stats AS (
                    SELECT a.contributor_id, count(*) AS opened, count(*) FILTER (WHERE a.merged_at IS NOT NULL) AS merged
                    %s %s AND a.contributor_id IS NOT NULL GROUP BY a.contributor_id
                )
                SELECT c.login, c.name, c.avatar_url, c.html_url, c.bot AS is_bot, x.commits,
                       coalesce(p.opened, 0) AS pull_requests_opened, coalesce(p.merged, 0) AS pull_requests_merged,
                       x.repository_count, x.first_activity_utc, x.last_activity_utc,
                       x.commits + 2 * coalesce(p.opened, 0) + 3 * coalesce(p.merged, 0) + 5 * x.repository_count AS score,
                       count(*) OVER () AS total_count
                FROM commit_stats x JOIN contributors c ON c.id = x.contributor_id
                LEFT JOIN pr_stats p ON p.contributor_id = x.contributor_id
                WHERE strpos(lower(c.login), :search) > 0 OR strpos(lower(coalesce(c.name, '')), :search) > 0
                ORDER BY %s %s, c.id LIMIT :first OFFSET :offset
                """.formatted(COMMITS, commits.where(), PULLS, pulls.where(), sort, descending ? "DESC" : "ASC"))
                .params(params).query(ContributorResult.class).list();
        Long totalCount = rows.isEmpty() ? null : rows.getFirst().totalCount();
        if (rows.isEmpty() && offset == 0) {
            totalCount = 0L;
        }
        return page(rows, first, offset > 0, totalCount, ContributorResult::stats,
                last -> encode("contributors:" + (offset + first)));
    }

    Connection<?> activity(Filters filters, String type, String state, String after, int first) {
        boolean pulls = "pull-requests".equals(type);
        if (!pulls && !"commits".equals(type)) {
            throw badRequest("Activity type must be commits or pull-requests.");
        }
        if (!pulls && state != null) {
            throw badRequest("PR state is available only for pull-requests activity.");
        }
        String date = pulls ? "a.updated_at" : "a.committed_at";
        Scope scope = scope(filters, date);
        String status = state == null ? "" : switch (state) {
            case "open" -> " AND a.state = 'open'";
            case "merged" -> " AND a.merged_at IS NOT NULL";
            case "closed" -> " AND a.state = 'closed' AND a.merged_at IS NULL";
            default -> throw badRequest("Unknown PR state.");
        };
        Cursor cursor = cursor(after, type);
        String where = scope.where() + status;
        if (cursor != null) {
            where += " AND (" + date + ", a.id) < (:cursorDate, :cursorId)";
            scope.params().put("cursorDate", cursor.date());
            scope.params().put("cursorId", cursor.id());
        }
        scope.params().put("first", first + 1);
        String suffix = where + " ORDER BY " + date + " DESC, a.id DESC LIMIT :first";
        if (pulls) {
            var rows = query("""
                    SELECT a.id, a.number, a.title, a.state, a.created_at, a.updated_at, a.merged_at, a.author_login,
                           r.full_name
                    """ + PULLS + suffix, scope).query(PullRow.class).list();
            return page(rows, first, cursor != null, null, PullRow::view,
                    last -> encode(new Cursor(last.updatedAt(), last.id()).serialize(type)));
        }
        var rows = query("""
                SELECT a.id, a.sha, a.message, a.committed_at, a.author_name, c.login, c.avatar_url, r.full_name
                """ + COMMITS + suffix, scope).query(CommitRow.class).list();
        return page(rows, first, cursor != null, null, CommitRow::view,
                last -> encode(new Cursor(last.committedAt(), last.id()).serialize(type)));
    }

    private JdbcClient.StatementSpec query(String sql, Scope scope) {
        return jdbc.sql(sql).params(scope.params());
    }

    private static Scope scope(Filters filters, String date) {
        return scope(filters, date, false);
    }

    private static Scope scope(Filters filters, String date, boolean publicOnly) {
        if (filters.startDate() != null && filters.endDate() != null && filters.startDate().isAfter(filters.endDate())) {
            throw badRequest("startDate must be at or before endDate.");
        }
        String where = " WHERE r.active AND r.provider = :provider";
        Map<String, Object> params = new HashMap<>();
        params.put("provider", Boolean.TRUE.equals(filters.demo()) ? "demo" : "github");
        if (publicOnly) {
            where += """
                     AND EXISTS (SELECT 1 FROM public_github_repositories p
                                 WHERE p.id = r.id AND p.publication_epoch = a.publication_epoch)
                    """;
        }
        if (filters.repository() != null && !filters.repository().isBlank()) {
            where += " AND r.full_name = :repository";
            params.put("repository", filters.repository().strip().toLowerCase(Locale.ROOT));
        }
        if (filters.contributor() != null && !filters.contributor().isBlank()) {
            where += " AND lower(c.login) = :contributor";
            params.put("contributor", filters.contributor().strip().toLowerCase(Locale.ROOT));
        }
        if (Boolean.TRUE.equals(filters.excludeBots())) {
            where += " AND coalesce(c.bot, false) = false";
        }
        if (date != null && filters.startDate() != null) {
            where += " AND " + date + " >= :startDate";
            params.put("startDate", filters.startDate().atOffset(ZoneOffset.UTC));
        }
        if (date != null && filters.endDate() != null) {
            where += " AND " + date + " <= :endDate";
            params.put("endDate", filters.endDate().atOffset(ZoneOffset.UTC));
        }
        return new Scope(where, params);
    }

    private static <R, T> Connection<T> page(List<R> rows, int first, boolean previous, Long total,
                                             Function<R, T> convert, Function<R, String> cursor) {
        boolean more = rows.size() > first;
        List<R> visible = rows.subList(0, Math.min(first, rows.size()));
        return new Connection<>(visible.stream().map(convert).toList(),
                new PageInfo(more, previous, visible.isEmpty() ? null : cursor.apply(visible.getLast()), total));
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String after) {
        return new String(Base64.getUrlDecoder().decode(after), StandardCharsets.UTF_8);
    }

    private static int offset(String after) {
        if (after == null) {
            return 0;
        }
        try {
            String[] parts = decode(after).split(":", 2);
            if (parts.length == 2 && "contributors".equals(parts[0])) {
                int offset = Integer.parseInt(parts[1]);
                if (offset > 0 && offset <= Integer.MAX_VALUE - 100) {
                    return offset;
                }
            }
        } catch (IllegalArgumentException malformed) {
            throw badRequest("Invalid contributor cursor.");
        }
        throw badRequest("Invalid contributor cursor.");
    }

    private static Cursor cursor(String after, String type) {
        if (after == null) {
            return null;
        }
        try {
            String[] parts = decode(after).split("\\|", -1);
            if (parts.length == 3 && type.equals(parts[0])) {
                long id = Long.parseLong(parts[2]);
                if (id > 0) {
                    return new Cursor(OffsetDateTime.parse(parts[1]), id);
                }
            }
        } catch (DateTimeParseException | IllegalArgumentException malformed) {
            throw badRequest("Invalid activity cursor.");
        }
        throw badRequest("Invalid activity cursor.");
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    record Filters(Instant startDate, Instant endDate, String repository, String contributor, Boolean excludeBots,
                   Boolean demo) {}
    private record Scope(String where, Map<String, Object> params) {}
    private record Cursor(OffsetDateTime date, long id) {
        String serialize(String type) {
            return type + "|" + date + "|" + id;
        }
    }
    record Summary(long totalCommits, long totalPullRequests, long mergedPullRequests, long openPullRequests,
                   long contributorCount, long repositoryCount, double avgPrCycleHours, double medianPrCycleHours,
                   double p95PrCycleHours) {}
    record CommitTrend(LocalDate date, long commits) {}
    record PrCycle(LocalDate date, double avgHours, long mergedCount) {}
    record Connection<T>(List<T> items, PageInfo pageInfo) {}
    record PageInfo(boolean hasNextPage, boolean hasPreviousPage, String endCursor, Long totalCount) {}
    record ContributorStats(String login, String name, String avatarUrl, String htmlUrl, boolean isBot, long commits,
                            long pullRequestsOpened, long pullRequestsMerged, long repositoryCount,
                            OffsetDateTime firstActivityUtc, OffsetDateTime lastActivityUtc, long score) {}
    private record ContributorResult(String login, String name, String avatarUrl, String htmlUrl, boolean isBot,
                                     long commits, long pullRequestsOpened, long pullRequestsMerged, long repositoryCount,
                                     OffsetDateTime firstActivityUtc, OffsetDateTime lastActivityUtc, long score,
                                     long totalCount) {
        ContributorStats stats() {
            return new ContributorStats(login, name, avatarUrl, htmlUrl, isBot, commits, pullRequestsOpened,
                    pullRequestsMerged, repositoryCount, firstActivityUtc, lastActivityUtc, score);
        }
    }
    record RepositoryRef(String fullName) {}
    record ContributorRef(String login, String avatarUrl) {}
    record CommitActivity(String sha, String message, OffsetDateTime committedAt, String authorName,
                          ContributorRef contributor, RepositoryRef repository) {}
    record PullActivity(int number, String title, String state, OffsetDateTime createdAt, OffsetDateTime updatedAt,
                        OffsetDateTime mergedAt, String authorLogin, RepositoryRef repository) {}
    private record CommitRow(long id, String sha, String message, OffsetDateTime committedAt, String authorName,
                             String login, String avatarUrl, String fullName) {
        CommitActivity view() {
            return new CommitActivity(sha, message, committedAt, authorName,
                    login == null ? null : new ContributorRef(login, avatarUrl), new RepositoryRef(fullName));
        }
    }
    private record PullRow(long id, int number, String title, String state, OffsetDateTime createdAt,
                           OffsetDateTime updatedAt, OffsetDateTime mergedAt, String authorLogin, String fullName) {
        PullActivity view() {
            return new PullActivity(number, title, state, createdAt, updatedAt, mergedAt, authorLogin,
                    new RepositoryRef(fullName));
        }
    }
}
