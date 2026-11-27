package com.devdynamics.platform.sync;

import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.devdynamics.platform.search.SearchRevision;
import com.devdynamics.platform.sync.GitHubClient.Commit;
import com.devdynamics.platform.sync.GitHubClient.Contributor;
import com.devdynamics.platform.sync.GitHubClient.Metadata;
import com.devdynamics.platform.sync.GitHubClient.PullRequest;

@Repository
class SyncStore {
    private final JdbcClient jdbc;
    private final SearchRevision search;
    private final SyncMetrics metrics;

    SyncStore(JdbcClient jdbc, SearchRevision search, SyncMetrics metrics) {
        this.jdbc = jdbc;
        this.search = search;
        this.metrics = metrics;
    }

    Optional<Target> target(long id) {
        return jdbc.sql("SELECT id, full_name, provider, active FROM tracked_repositories WHERE id = :id FOR UPDATE")
                .param("id", id).query(Target.class).optional();
    }

    void enqueue(long repositoryId) {
        jdbc.sql("""
                INSERT INTO sync_runs (repository_id, triggered_by, status) VALUES (:id, 'manual', 'QUEUED')
                ON CONFLICT (repository_id) WHERE completed_at IS NULL DO NOTHING
                """).param("id", repositoryId).update();
    }

    void enqueueDue() {
        jdbc.sql("""
                INSERT INTO sync_runs (repository_id, triggered_by, status)
                SELECT r.id, 'scheduled', 'QUEUED'
                FROM tracked_repositories r
                WHERE r.active AND r.provider = 'github' AND r.sync_interval_minutes IS NOT NULL
                  AND NOT EXISTS (
                    SELECT 1 FROM sync_runs s WHERE s.repository_id = r.id AND
                      (s.completed_at IS NULL OR s.completed_at > now() - r.sync_interval_minutes * interval '1 minute')
                  )
                ON CONFLICT (repository_id) WHERE completed_at IS NULL DO NOTHING
                """).update();
    }

    Optional<RunView> latest(long repositoryId) {
        return jdbc.sql("""
                SELECT id, repository_id, status, phase, triggered_by AS trigger, queued_at AS queued_at_utc,
                    started_at AS started_at_utc, completed_at AS completed_at_utc, commits_ingested,
                    pulls_ingested AS pull_requests_ingested, contributors_added, truncated, error,
                    CASE WHEN completed_at IS NOT NULL AND started_at IS NOT NULL
                         THEN round(extract(epoch FROM completed_at - started_at) * 1000)::bigint END AS duration_ms,
                    CASE WHEN status IN ('RATE_LIMITED', 'RETRYING') THEN retry_at END AS retry_at_utc
                FROM sync_runs WHERE repository_id = :id ORDER BY queued_at DESC, id DESC LIMIT 1
                """).param("id", repositoryId).query(RunView.class).optional();
    }

    Optional<Job> next() {
        return jdbc.sql("""
                SELECT s.id, s.repository_id, s.phase, s.next_url, s.window_end, s.attempts,
                       r.full_name, r.active, r.commits_synced_through, r.pulls_synced_through
                FROM sync_runs s JOIN tracked_repositories r ON r.id = s.repository_id
                WHERE s.completed_at IS NULL AND s.retry_at <= now()
                  AND NOT EXISTS (SELECT 1 FROM sync_runs WHERE rate_limited_until > now())
                ORDER BY s.retry_at, s.id LIMIT 1 FOR UPDATE OF r, s SKIP LOCKED
                """).query((rs, row) -> new Job(rs.getLong("id"), rs.getLong("repository_id"),
                        Phase.valueOf(rs.getString("phase")), rs.getString("next_url"), instant(rs, "window_end"),
                        rs.getInt("attempts"), rs.getString("full_name"), rs.getBoolean("active"),
                        instant(rs, "commits_synced_through"), instant(rs, "pulls_synced_through"))).optional();
    }

    void metadata(long repositoryId, Metadata metadata) {
        jdbc.sql("""
                UPDATE tracked_repositories SET external_id = :external, description = :description,
                       html_url = :url, default_branch = :branch, private_repository = :private
                WHERE id = :id
                """).param("id", repositoryId).param("external", metadata.externalId())
                .param("description", metadata.description()).param("url", metadata.htmlUrl())
                .param("branch", metadata.defaultBranch()).param("private", metadata.privateRepo()).update();
    }

    void progress(Job job, Phase phase, URI next, Instant windowEnd, Instant rateLimit, Counts counts) {
        boolean done = phase == Phase.DONE;
        jdbc.sql("""
                UPDATE sync_runs SET phase = :phase, next_url = :next, window_end = :windowEnd,
                    started_at = coalesce(started_at, now()), completed_at = CASE WHEN :done THEN clock_timestamp() END,
                    status = :status, retry_at = coalesce(:retry, now()), rate_limited_until = :retry,
                    truncated = :paused, attempts = 0, error = null,
                    commits_ingested = commits_ingested + :commits, pulls_ingested = pulls_ingested + :pulls,
                    contributors_added = contributors_added + :contributors
                WHERE id = :id
                """).param("id", job.id()).param("phase", phase.name()).param("next", next == null ? null : next.toString())
                .param("windowEnd", timestamp(windowEnd)).param("done", done)
                .param("status", done ? "SUCCEEDED" : rateLimit != null ? "RATE_LIMITED" : "RUNNING")
                .param("retry", timestamp(rateLimit)).param("paused", !done && rateLimit != null)
                .param("commits", counts.commits()).param("pulls", counts.pulls())
                .param("contributors", counts.contributors()).update();
        if (counts.commits() != 0 || counts.pulls() != 0) {
            search.changed();
            metrics.pageCommitted(counts.commits(), counts.pulls());
        }
        if (done) {
            metrics.runCompleted(true, durationMs(job.id()));
        }
    }

    void pause(Job job, String status, String error, Instant retry, boolean rateLimited) {
        jdbc.sql("""
                UPDATE sync_runs SET status = :status, error = :error, truncated = true,
                    started_at = coalesce(started_at, now()), completed_at = CASE WHEN :terminal THEN clock_timestamp() END,
                    retry_at = coalesce(:retry, now()),
                    rate_limited_until = CASE WHEN :limited THEN CAST(:retry AS timestamptz) END,
                    attempts = attempts + CASE WHEN :limited THEN 0 ELSE 1 END
                WHERE id = :id
                """).param("id", job.id()).param("status", status).param("error", error)
                .param("retry", timestamp(retry)).param("terminal", retry == null)
                .param("limited", rateLimited).update();
        if ("FAILED".equals(status)) {
            metrics.runCompleted(false, durationMs(job.id()));
        }
    }

    private long durationMs(long id) {
        return jdbc.sql("""
                SELECT greatest(0, round(extract(epoch FROM completed_at - started_at) * 1000)::bigint)
                FROM sync_runs WHERE id = :id
                """).param("id", id).query(Long.class).single();
    }

    void completeFeed(Job job) {
        String column = job.phase() == Phase.PULLS ? "pulls_synced_through" : "commits_synced_through";
        jdbc.sql("UPDATE tracked_repositories SET " + column + " = greatest(" + column
                + ", :watermark) WHERE id = :id")
                .param("id", job.repositoryId()).param("watermark", timestamp(job.windowEnd())).update();
    }

    Counts saveCommits(long repositoryId, List<Commit> items) {
        var contributors = resolve(items, Commit::contributor);
        for (Commit item : items) {
            jdbc.sql("""
                    INSERT INTO commits (repository_id, contributor_id, sha, author_name, author_email, message, committed_at)
                    VALUES (:repo, :contributor, :sha, :author, :email, :message, :committed)
                    ON CONFLICT (repository_id, sha) DO UPDATE SET
                        contributor_id = coalesce(excluded.contributor_id, commits.contributor_id)
                    """).param("repo", repositoryId).param("contributor", contributors.id(item.contributor()))
                    .param("sha", item.sha()).param("author", left(item.authorName(), 150))
                    .param("email", left(item.authorEmail(), 255)).param("message", item.message())
                    .param("committed", timestamp(item.committedAt())).update();
        }
        return new Counts(items.size(), 0, contributors.added());
    }

    Counts savePulls(long repositoryId, List<PullRequest> items) {
        var contributors = resolve(items, PullRequest::contributor);
        for (PullRequest item : items) {
            jdbc.sql("""
                    INSERT INTO pull_requests (repository_id, contributor_id, external_id, number, title, state,
                         author_login, created_at, updated_at, merged_at, closed_at)
                    VALUES (:repo, :contributor, :external, :number, :title, :state, :author, :created, :updated, :merged, :closed)
                    ON CONFLICT (repository_id, number) DO UPDATE SET
                         contributor_id = coalesce(excluded.contributor_id, pull_requests.contributor_id),
                         title = excluded.title, state = excluded.state,
                         author_login = excluded.author_login, updated_at = excluded.updated_at,
                         merged_at = excluded.merged_at, closed_at = excluded.closed_at
                    WHERE excluded.updated_at >= pull_requests.updated_at
                    """).param("repo", repositoryId).param("contributor", contributors.id(item.contributor()))
                    .param("external", item.externalId()).param("number", item.number()).param("title", left(item.title(), 500))
                    .param("state", item.state()).param("author", item.authorLogin()).param("created", timestamp(item.createdAt()))
                    .param("updated", timestamp(item.updatedAt())).param("merged", timestamp(item.mergedAt()))
                    .param("closed", timestamp(item.closedAt())).update();
        }
        return new Counts(0, items.size(), contributors.added());
    }

    private <T> ResolvedContributors resolve(List<T> items, Function<T, Contributor> author) {
        var ids = new HashMap<String, Long>();
        int added = 0;
        for (T item : items) {
            Contributor contributor = author.apply(item);
            if (contributor == null || ids.containsKey(contributor.externalId())) {
                continue;
            }
            Optional<Long> inserted = jdbc.sql("""
                    INSERT INTO contributors (provider, external_id, login, avatar_url, html_url, bot)
                    VALUES ('github', :external, :login, :avatar, :url, :bot)
                    ON CONFLICT (provider, external_id) DO NOTHING RETURNING id
                    """).param("external", contributor.externalId()).param("login", contributor.login())
                    .param("avatar", contributor.avatarUrl()).param("url", contributor.htmlUrl())
                    .param("bot", contributor.bot()).query(Long.class).optional();
            if (inserted.isPresent()) {
                added++;
            }
            long id = inserted.orElseGet(() -> jdbc.sql("""
                    UPDATE contributors SET login = :login, avatar_url = :avatar, html_url = :url, bot = :bot
                    WHERE provider = 'github' AND external_id = :external RETURNING id
                    """).param("external", contributor.externalId()).param("login", contributor.login())
                    .param("avatar", contributor.avatarUrl()).param("url", contributor.htmlUrl())
                    .param("bot", contributor.bot()).query(Long.class).single());
            ids.put(contributor.externalId(), id);
        }
        return new ResolvedContributors(ids, added);
    }

    private static String left(String value, int limit) {
        if (value == null || value.codePointCount(0, value.length()) <= limit) {
            return value;
        }
        return value.substring(0, value.offsetByCodePoints(0, limit));
    }

    static OffsetDateTime timestamp(Instant instant) {
        return instant == null ? null : instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet result, String column) throws SQLException {
        OffsetDateTime value = result.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    enum Phase { METADATA, HEAD, COMMITS, PULLS, DONE }
    record Target(long id, String fullName, String provider, boolean active) {}
    record Job(long id, long repositoryId, Phase phase, String nextUrl, Instant windowEnd, int attempts,
               String fullName, boolean active, Instant commitsSyncedThrough, Instant pullsSyncedThrough) {}
    record Counts(int commits, int pulls, int contributors) {
        static final Counts NONE = new Counts(0, 0, 0);
    }
    record RunView(long id, long repositoryId, String status, String phase, String trigger,
                   OffsetDateTime queuedAtUtc, OffsetDateTime startedAtUtc, OffsetDateTime completedAtUtc,
                   int commitsIngested, int pullRequestsIngested, int contributorsAdded, boolean truncated,
                   String error, Long durationMs, OffsetDateTime retryAtUtc) {}
    private record ResolvedContributors(HashMap<String, Long> ids, int added) {
        Long id(Contributor contributor) {
            return contributor == null ? null : ids.get(contributor.externalId());
        }
    }
}
