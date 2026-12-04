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
import java.util.UUID;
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
        return jdbc.sql("""
                SELECT id, full_name, provider, active,
                       (external_id IS NOT NULL AND NOT private_repository) AS verified_public
                FROM tracked_repositories WHERE id = :id FOR UPDATE
                """)
                .param("id", id).query(Target.class).optional();
    }

    private static final String ENQUEUE = """
            INSERT INTO sync_runs (repository_id, triggered_by, status, backfill, history_start, lookback_days,
                                   request_budget, page_budget, record_budget, execution_seconds, publication_epoch)
            SELECT r.id, :trigger, 'QUEUED', :backfill, r.history_start, r.lookback_days,
                   r.request_budget, r.page_budget, r.record_budget, r.execution_seconds,
                   CASE WHEN r.publication_approved THEN r.publication_epoch END
            FROM tracked_repositories r WHERE r.active AND r.provider = 'github'
            """;
    private static final String DEDUPLICATE = " ON CONFLICT (repository_id) WHERE completed_at IS NULL DO NOTHING";

    int enqueue(long repositoryId, boolean backfill) {
        return enqueue(repositoryId, backfill, backfill ? "backfill" : "manual");
    }

    int enqueue(long repositoryId, boolean backfill, String trigger) {
        return jdbc.sql(ENQUEUE + " AND r.id = :id" + DEDUPLICATE)
                .param("trigger", trigger).param("backfill", backfill)
                .param("id", repositoryId).update();
    }

    void enqueueDue() {
        jdbc.sql("WITH queued AS (" + ENQUEUE + """
                  AND r.sync_interval_minutes IS NOT NULL
                  AND NOT EXISTS (
                    SELECT 1 FROM sync_runs s WHERE s.repository_id = r.id AND
                      (s.completed_at IS NULL OR s.completed_at > now() - r.sync_interval_minutes * interval '1 minute')
                  )
                """ + DEDUPLICATE + " " + """
                RETURNING repository_id
                )
                INSERT INTO operator_audit_events (actor, action, outcome, repository_id)
                SELECT 'SYSTEM', 'SYNC', 'SUCCEEDED', repository_id FROM queued
                """).param("trigger", "scheduled").param("backfill", false).update();
    }

    Policy policy(long id) {
        return jdbc.sql("""
                SELECT history_start AS start_date, lookback_days, request_budget, page_budget, record_budget,
                       execution_seconds FROM tracked_repositories WHERE id = :id
                """).param("id", id).query(Policy.class).single();
    }

    void policy(long id, Policy policy) {
        jdbc.sql("""
                UPDATE tracked_repositories SET history_start = :start, lookback_days = :days,
                    request_budget = :requests, page_budget = :pages, record_budget = :records,
                    execution_seconds = :seconds WHERE id = :id
                """).param("id", id).param("start", policy.startDate()).param("days", policy.lookbackDays())
                .param("requests", policy.requestBudget()).param("pages", policy.pageBudget())
                .param("records", policy.recordBudget()).param("seconds", policy.executionSeconds()).update();
    }

    void publication(long id, boolean approved) {
        jdbc.sql("""
                UPDATE tracked_repositories SET publication_approved = :approved,
                    publication_epoch = publication_epoch + 1, public_verified_at = NULL, public_retry_at = NULL
                WHERE id = :id AND publication_approved IS DISTINCT FROM :approved
                """).param("id", id).param("approved", approved).update();
    }

    void revokeObservedPublication(long id) {
        jdbc.sql("""
                WITH revoked AS (
                    UPDATE tracked_repositories SET publication_approved = false,
                        publication_epoch = publication_epoch + 1, public_verified_at = NULL, public_retry_at = NULL
                    WHERE id = :id AND publication_approved
                    RETURNING id
                )
                INSERT INTO operator_audit_events (actor, action, outcome, repository_id)
                SELECT 'SYSTEM', 'PUBLICATION_REVOCATION', 'SUCCEEDED', id FROM revoked
                """).param("id", id).update();
    }

    void changePause(long id, boolean paused) {
        int changed = jdbc.sql("""
                UPDATE sync_runs SET status = :status, truncated = :paused,
                    retry_at = CASE WHEN :paused THEN retry_at ELSE greatest(now(), retry_at) END,
                    slice_started_at = CASE WHEN :paused THEN slice_started_at END,
                    slice_requests = CASE WHEN :paused THEN slice_requests ELSE 0 END,
                    slice_pages = CASE WHEN :paused THEN slice_pages ELSE 0 END,
                    slice_records = CASE WHEN :paused THEN slice_records ELSE 0 END,
                    attempts = CASE WHEN :paused THEN attempts ELSE 0 END, recent_worker = NULL, error = NULL
                WHERE repository_id = :id AND completed_at IS NULL AND (status = 'PAUSED') <> :paused
                """).param("id", id).param("status", paused ? "PAUSED" : "QUEUED").param("paused", paused).update();
        if (changed > 0) metrics.transition(paused ? "paused" : "resumed");
    }

    Optional<RunView> latest(long repositoryId) {
        return jdbc.sql("""
                SELECT id, repository_id, status, phase, triggered_by AS trigger, queued_at AS queued_at_utc,
                    started_at AS started_at_utc, completed_at AS completed_at_utc, commits_ingested,
                    pulls_ingested AS pull_requests_ingested, contributors_added, truncated, error,
                    CASE WHEN completed_at IS NOT NULL AND started_at IS NOT NULL
                         THEN round(extract(epoch FROM completed_at - started_at) * 1000)::bigint END AS duration_ms,
                    CASE WHEN status IN ('RATE_LIMITED', 'RETRYING') THEN retry_at END AS retry_at_utc,
                    commits_window_start AS commits_window_start_utc, pulls_window_start AS pulls_window_start_utc,
                    window_end AS window_end_utc, backfill,
                    requests_attempted, pages_committed, records_received, retries, failures,
                    commits_inserted, pulls_inserted, commits_updated, pulls_updated,
                    commits_completed_at AS commits_completed_at_utc, pulls_completed_at AS pulls_completed_at_utc,
                    provisional_observed_at
                FROM sync_runs WHERE repository_id = :id ORDER BY queued_at DESC, id DESC LIMIT 1
                """).param("id", repositoryId).query(RunView.class).optional();
    }

    Optional<Job> next() {
        // Preserve one in-flight GitHub request even if two web instances overlap during a deploy.
        if (!takeWorkerLock()) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT s.id, s.repository_id, s.phase, s.next_url, s.window_end, s.attempts,
                       r.full_name, r.active, r.external_id, r.commits_synced_through, r.pulls_synced_through,
                       s.backfill, s.history_start, s.lookback_days, s.request_budget, s.page_budget,
                       s.record_budget, s.execution_seconds, s.slice_started_at, s.slice_requests, s.slice_pages,
                       s.slice_records, s.publication_epoch, s.commits_window_start, s.pulls_window_start,
                       s.triggered_by = 'recent' AS recent, s.recent_worker,
                       (r.publication_approved AND r.publication_epoch = s.publication_epoch) AS publication_current
                FROM sync_runs s JOIN tracked_repositories r ON r.id = s.repository_id
                WHERE s.completed_at IS NULL AND (
                    NOT r.active OR (s.publication_epoch IS NOT NULL AND
                        (NOT r.publication_approved OR r.publication_epoch <> s.publication_epoch))
                    OR (s.status <> 'PAUSED' AND s.retry_at <= now()
                        AND NOT EXISTS (SELECT 1 FROM sync_runs WHERE rate_limited_until > now())
                        AND NOT EXISTS (SELECT 1 FROM tracked_repositories WHERE public_rate_limited_until > now())
                        AND NOT EXISTS (SELECT 1 FROM github_request_cooldown WHERE retry_at > now()))
                )
                ORDER BY s.last_attempt_at NULLS FIRST, s.retry_at, s.id LIMIT 1 FOR UPDATE OF r, s SKIP LOCKED
                """).query((rs, row) -> new Job(rs.getLong("id"), rs.getLong("repository_id"),
                        Phase.valueOf(rs.getString("phase")), rs.getString("next_url"), instant(rs, "window_end"),
                        rs.getInt("attempts"), rs.getString("full_name"), rs.getBoolean("active"),
                        instant(rs, "commits_synced_through"), instant(rs, "pulls_synced_through"),
                        new Plan(rs.getBoolean("backfill"), instant(rs, "history_start"), rs.getInt("lookback_days"),
                                rs.getInt("request_budget"), rs.getInt("page_budget"), rs.getInt("record_budget"),
                                rs.getInt("execution_seconds"), instant(rs, "slice_started_at"),
                                rs.getInt("slice_requests"), rs.getInt("slice_pages"), rs.getInt("slice_records")),
                        rs.getString("external_id"), rs.getObject("publication_epoch", Long.class),
                        rs.getBoolean("publication_current"), instant(rs, "commits_window_start"),
                        instant(rs, "pulls_window_start"), rs.getBoolean("recent"),
                        rs.getObject("recent_worker", UUID.class))).optional();
    }

    private boolean takeWorkerLock() {
        return jdbc.sql("SELECT pg_try_advisory_xact_lock(846734, 1)").query(Boolean.class).single();
    }

    boolean canStartGitHubRequest() {
        return takeWorkerLock() && jdbc.sql("""
                SELECT NOT EXISTS (SELECT 1 FROM github_request_cooldown WHERE retry_at > now())
                   AND NOT EXISTS (SELECT 1 FROM sync_runs WHERE rate_limited_until > now())
                   AND NOT EXISTS (SELECT 1 FROM tracked_repositories WHERE public_rate_limited_until > now())
                """).query(Boolean.class).single();
    }

    void deferGitHubRequests(Instant retry) {
        if (retry != null) {
            jdbc.sql("""
                    INSERT INTO github_request_cooldown (id, retry_at) VALUES (1, :retry)
                    ON CONFLICT (id) DO UPDATE SET retry_at = greatest(github_request_cooldown.retry_at, excluded.retry_at)
                    """).param("retry", timestamp(retry)).update();
        }
    }

    Optional<PublicationCheck> duePublicationCheck() {
        if (!takeWorkerLock()) {
            return Optional.empty();
        }
        return jdbc.sql("""
                SELECT id, full_name, external_id, publication_epoch FROM tracked_repositories
                WHERE provider = 'github' AND active AND publication_approved
                  AND (public_verified_at IS NULL OR public_verified_at < now() - interval '20 minutes')
                  AND (public_retry_at IS NULL OR public_retry_at <= now())
                  AND NOT EXISTS (SELECT 1 FROM tracked_repositories WHERE public_rate_limited_until > now())
                  AND NOT EXISTS (SELECT 1 FROM sync_runs WHERE rate_limited_until > now())
                  AND NOT EXISTS (SELECT 1 FROM github_request_cooldown WHERE retry_at > now())
                ORDER BY public_verified_at NULLS FIRST, id LIMIT 1 FOR UPDATE SKIP LOCKED
                """).query(PublicationCheck.class).optional();
    }

    Optional<StatusView> status(long id, boolean schedulingEnabled) {
        return jdbc.sql("""
                SELECT r.publication_approved, r.public_verified_at, r.sync_interval_minutes,
                       CASE WHEN r.external_id IS NOT NULL THEN r.private_repository END AS private_repository,
                       (SELECT count(*) FROM commits WHERE repository_id = r.id) AS unique_commits,
                       (SELECT count(*) FROM pull_requests WHERE repository_id = r.id) AS unique_pull_requests,
                       runs.last_successful_sync_at,
                       CASE WHEN :enabled AND r.active AND r.sync_interval_minutes IS NOT NULL AND NOT runs.unfinished
                            THEN greatest(now(), runs.last_finished_at + r.sync_interval_minutes * interval '1 minute')
                       END AS next_eligible_sync_at,
                       :enabled AS scheduling_enabled
                FROM tracked_repositories r CROSS JOIN LATERAL (
                    SELECT max(completed_at) FILTER (WHERE status = 'SUCCEEDED' AND NOT backfill) AS last_successful_sync_at,
                           max(completed_at) AS last_finished_at,
                           coalesce(bool_or(completed_at IS NULL), false) AS unfinished
                    FROM sync_runs WHERE repository_id = r.id
                ) runs WHERE r.id = :id
                """).param("enabled", schedulingEnabled).param("id", id).query(StatusView.class).optional();
    }

    void publicationRetry(long id, Instant retry, boolean rateLimited, boolean unverified) {
        jdbc.sql("""
                UPDATE tracked_repositories SET public_retry_at = :retry,
                    public_rate_limited_until = CASE WHEN :limited THEN CAST(:retry AS timestamptz) END,
                    public_verified_at = CASE WHEN :unverified THEN NULL ELSE public_verified_at END
                WHERE id = :id
                """).param("id", id).param("retry", timestamp(retry)).param("limited", rateLimited)
                .param("unverified", unverified).update();
    }

    void beginRequest(Job job) {
        jdbc.sql("""
                UPDATE sync_runs SET slice_started_at = coalesce(slice_started_at, clock_timestamp()),
                    slice_requests = slice_requests + 1, requests_attempted = requests_attempted + 1,
                    last_attempt_at = clock_timestamp(),
                    started_at = coalesce(started_at, clock_timestamp()) WHERE id = :id
                """).param("id", job.id()).update();
    }

    void deferReservedRequest(Job job, Instant retryAt) {
        jdbc.sql("""
                UPDATE sync_runs SET slice_requests = slice_requests - 1, requests_attempted = requests_attempted - 1,
                    status = 'RATE_LIMITED', retry_at = :retry, error = 'Shared GitHub request reserve reached.',
                    recent_worker = NULL, slice_started_at = NULL
                WHERE id = :id
                """)
                .param("retry", timestamp(retryAt)).param("id", job.id()).update();
        metrics.transition("rate_limited");
    }

    boolean hasCurrentPublicFetchVerification(Job job) {
        return jdbc.sql("""
                SELECT EXISTS (
                    SELECT 1 FROM public_github_repositories p
                    JOIN tracked_repositories r ON r.id = p.id
                    WHERE p.id = :id AND p.publication_epoch = :epoch AND r.external_id = :external
                      AND p.public_verified_at > clock_timestamp() - interval '29 minutes 30 seconds'
                )
                """).param("id", job.repositoryId()).param("epoch", job.publicationEpoch())
                .param("external", job.externalId()).query(Boolean.class).single();
    }

    void waitForPublicFetchVerification(Job job) {
        jdbc.sql("""
                UPDATE sync_runs SET status = 'RETRYING', retry_at = clock_timestamp() + interval '60 seconds',
                    error = 'Waiting for current anonymous public verification.', slice_started_at = NULL
                WHERE id = :id
                """).param("id", job.id()).update();
    }

    void recentWorker(Job job, UUID worker) {
        jdbc.sql("UPDATE sync_runs SET recent_worker = :worker WHERE id = :id")
                .param("worker", worker).param("id", job.id()).update();
    }

    void finishRecent(Job job, boolean partial, Counts counts, Instant rateLimit) {
        progress(job, Phase.DONE, null, job.windowEnd(), rateLimit, counts, partial);
    }

    void countPage(Job job, int received) {
        jdbc.sql("""
                UPDATE sync_runs SET slice_pages = slice_pages + 1, slice_records = slice_records + :received,
                    pages_committed = pages_committed + 1, records_received = records_received + :received
                WHERE id = :id
                """).param("id", job.id()).param("received", received).update();
    }

    void budgetPause(Job job) {
        jdbc.sql("UPDATE sync_runs SET status = 'PAUSED', truncated = true, error = 'Slice budget reached.' WHERE id = :id")
                .param("id", job.id()).update();
        metrics.transition("paused");
    }

    void metadata(long repositoryId, Metadata metadata) {
        jdbc.sql("""
                UPDATE tracked_repositories SET external_id = :external, description = :description,
                       html_url = :url, default_branch = :branch, private_repository = :private,
                       public_verified_at = CASE WHEN :private THEN NULL ELSE public_verified_at END
                WHERE id = :id
                """).param("id", repositoryId).param("external", metadata.externalId())
                .param("description", metadata.description()).param("url", metadata.htmlUrl())
                .param("branch", metadata.defaultBranch()).param("private", metadata.privateRepo()).update();
    }

    void verifyPublication(long id, long epoch) {
        jdbc.sql("""
                UPDATE tracked_repositories SET public_verified_at = clock_timestamp()
                WHERE id = :id AND publication_approved AND publication_epoch = :epoch AND NOT private_repository
                """).param("id", id).param("epoch", epoch).update();
    }

    void freezeWindows(Job job, Instant commitsStart, Instant pullsStart) {
        jdbc.sql("""
                UPDATE sync_runs SET commits_window_start = :commits, pulls_window_start = :pulls WHERE id = :id
                """).param("id", job.id()).param("commits", timestamp(commitsStart))
                .param("pulls", timestamp(pullsStart)).update();
    }

    void progress(Job job, Phase phase, URI next, Instant windowEnd, Instant rateLimit, Counts counts) {
        progress(job, phase, next, windowEnd, rateLimit, counts, false);
    }

    private void progress(Job job, Phase phase, URI next, Instant windowEnd, Instant rateLimit, Counts counts,
                          boolean partial) {
        boolean done = phase == Phase.DONE;
        String status = done ? job.recent() ? partial ? "PARTIAL" : "PROVISIONAL" : "SUCCEEDED"
                : rateLimit != null ? "RATE_LIMITED" : "RUNNING";
        jdbc.sql("""
                UPDATE sync_runs SET phase = :phase, next_url = :next, window_end = :windowEnd,
                    started_at = coalesce(started_at, now()), completed_at = CASE WHEN :done THEN clock_timestamp() END,
                    status = :status, retry_at = coalesce(:retry, now()), rate_limited_until = :retry,
                    truncated = :paused, attempts = 0, error = null,
                    provisional_observed_at = CASE WHEN :provisional THEN :windowEnd ELSE provisional_observed_at END,
                    commits_ingested = commits_ingested + :commits, pulls_ingested = pulls_ingested + :pulls,
                    commits_inserted = commits_inserted + :commitsInserted, pulls_inserted = pulls_inserted + :pullsInserted,
                    commits_updated = commits_updated + :commitsUpdated, pulls_updated = pulls_updated + :pullsUpdated,
                    contributors_added = contributors_added + :contributors
                WHERE id = :id
                """).param("id", job.id()).param("phase", phase.name()).param("next", next == null ? null : next.toString())
                .param("windowEnd", timestamp(windowEnd)).param("done", done)
                .param("status", status).param("provisional", done && job.recent() && !partial)
                .param("retry", timestamp(rateLimit)).param("paused", partial || (!done && rateLimit != null))
                .param("commits", counts.commits()).param("pulls", counts.pulls())
                .param("commitsInserted", counts.commitsInserted()).param("pullsInserted", counts.pullsInserted())
                .param("commitsUpdated", counts.commitsUpdated()).param("pullsUpdated", counts.pullsUpdated())
                .param("contributors", counts.contributors()).update();
        if (counts.commitsInserted() + counts.pullsInserted() + counts.commitsUpdated() + counts.pullsUpdated() > 0) {
            search.changed();
        }
        if (counts.commits() != 0 || counts.pulls() != 0) {
            metrics.pageCommitted(counts.commits(), counts.pulls());
            metrics.dispositions(counts);
        }
        if (done && job.recent()) metrics.transition(partial ? "partial" : "provisional");
        if (!done && rateLimit != null) metrics.transition("rate_limited");
        if (done && !job.recent()) {
            metrics.runCompleted(true, durationMs(job.id()));
        }
    }

    void pause(Job job, String status, String error, Instant retry, boolean rateLimited) {
        jdbc.sql("""
                UPDATE sync_runs SET status = :status, error = :error, truncated = true,
                    started_at = coalesce(started_at, now()), completed_at = CASE WHEN :terminal THEN clock_timestamp() END,
                    retry_at = coalesce(:retry, now()),
                    rate_limited_until = CASE WHEN :limited THEN CAST(:retry AS timestamptz)
                                              ELSE rate_limited_until END,
                    attempts = attempts + CASE WHEN :limited THEN 0 ELSE 1 END, recent_worker = NULL,
                    retries = retries + CASE WHEN :status IN ('RATE_LIMITED', 'RETRYING', 'PAUSED') THEN 1 ELSE 0 END,
                    failures = failures + CASE WHEN :status IN ('RETRYING', 'FAILED', 'PAUSED') THEN 1 ELSE 0 END
                WHERE id = :id
                """).param("id", job.id()).param("status", status).param("error", error)
                .param("retry", timestamp(retry)).param("terminal", retry == null && !"PAUSED".equals(status))
                .param("limited", rateLimited).update();
        if ("FAILED".equals(status)) {
            metrics.runCompleted(false, durationMs(job.id()));
        }
        switch (status) {
            case "RATE_LIMITED" -> metrics.transition("rate_limited");
            case "RETRYING" -> metrics.transition("retrying");
            case "PAUSED" -> metrics.transition("paused");
            default -> { }
        }
    }

    private long durationMs(long id) {
        return jdbc.sql("""
                SELECT greatest(0, round(extract(epoch FROM completed_at - started_at) * 1000)::bigint)
                FROM sync_runs WHERE id = :id
                """).param("id", id).query(Long.class).single();
    }

    void completeFeed(Job job) {
        boolean pulls = job.phase() == Phase.PULLS;
        String completed = pulls ? "pulls_completed_at" : "commits_completed_at";
        jdbc.sql("UPDATE sync_runs SET " + completed + " = clock_timestamp() WHERE id = :id")
                .param("id", job.id()).update();
        if (job.plan() != null && job.plan().backfill()) {
            return;
        }
        String column = pulls ? "pulls_synced_through" : "commits_synced_through";
        jdbc.sql("UPDATE tracked_repositories SET " + column + " = greatest(" + column
                + ", :watermark) WHERE id = :id")
                .param("id", job.repositoryId()).param("watermark", timestamp(job.windowEnd())).update();
    }

    Counts saveCommits(long repositoryId, List<Commit> items) {
        return saveCommits(repositoryId, items, null);
    }

    Counts saveCommits(long repositoryId, List<Commit> items, Long epoch) {
        var contributors = resolve(items, Commit::contributor);
        int inserted = 0;
        int updated = 0;
        for (Commit item : items) {
            int change = jdbc.sql("""
                    WITH inserted AS (
                        INSERT INTO commits (repository_id, contributor_id, sha, author_name, message, committed_at, publication_epoch)
                        VALUES (:repo, :contributor, :sha, :author, :message, :committed, :epoch)
                        ON CONFLICT (repository_id, sha) DO NOTHING RETURNING 1
                    ), updated AS (
                        UPDATE commits SET contributor_id = coalesce(:contributor, contributor_id),
                            publication_epoch = coalesce(:epoch, publication_epoch)
                        WHERE repository_id = :repo AND sha = :sha AND NOT EXISTS (SELECT 1 FROM inserted)
                          AND ((:contributor IS NOT NULL AND contributor_id IS DISTINCT FROM :contributor)
                            OR (:epoch IS NOT NULL AND publication_epoch IS DISTINCT FROM :epoch))
                        RETURNING 1
                    )
                    SELECT CASE WHEN EXISTS (SELECT 1 FROM inserted) THEN 1 WHEN EXISTS (SELECT 1 FROM updated) THEN 2 ELSE 0 END
                    """).param("repo", repositoryId).param("contributor", contributors.id(item.contributor()), java.sql.Types.BIGINT)
                    .param("sha", item.sha()).param("author", left(item.authorName(), 150))
                    .param("epoch", epoch, java.sql.Types.BIGINT).param("message", item.message())
                    .param("committed", timestamp(item.committedAt())).query(Integer.class).single();
            inserted += change == 1 ? 1 : 0;
            updated += change == 2 ? 1 : 0;
        }
        return new Counts(items.size(), 0, contributors.added(), inserted, 0, updated, 0);
    }

    Counts savePulls(long repositoryId, List<PullRequest> items) {
        return savePulls(repositoryId, items, null);
    }

    Counts savePulls(long repositoryId, List<PullRequest> items, Long epoch) {
        var contributors = resolve(items, PullRequest::contributor);
        int inserted = 0;
        int updated = 0;
        for (PullRequest item : items) {
            int change = jdbc.sql("""
                    WITH inserted AS (
                        INSERT INTO pull_requests (repository_id, contributor_id, external_id, number, title, state,
                            author_login, created_at, updated_at, merged_at, closed_at, publication_epoch)
                        VALUES (:repo, :contributor, :external, :number, :title, :state, :author, :created, :updated,
                            :merged, :closed, :epoch)
                        ON CONFLICT (repository_id, number) DO NOTHING RETURNING 1
                    ), updated AS (
                        UPDATE pull_requests SET contributor_id = coalesce(:contributor, contributor_id),
                            title = :title, state = :state, author_login = :author, updated_at = :updated,
                            merged_at = :merged, closed_at = :closed, publication_epoch = :epoch
                        WHERE repository_id = :repo AND number = :number AND NOT EXISTS (SELECT 1 FROM inserted)
                          AND (:updated > updated_at OR (:updated = updated_at
                            AND ROW(:title, :state, :author, :merged, :closed) IS NOT DISTINCT FROM
                                ROW(title, state, author_login, merged_at, closed_at)))
                          AND (ROW(coalesce(:contributor, contributor_id), :title, :state, :author,
                                   :updated, :merged, :closed) IS DISTINCT FROM
                               ROW(contributor_id, title, state, author_login, updated_at, merged_at, closed_at)
                            OR (:epoch IS NOT NULL AND publication_epoch IS DISTINCT FROM :epoch))
                        RETURNING 1
                    )
                    SELECT CASE WHEN EXISTS (SELECT 1 FROM inserted) THEN 1 WHEN EXISTS (SELECT 1 FROM updated) THEN 2 ELSE 0 END
                    """).param("repo", repositoryId).param("contributor", contributors.id(item.contributor()), java.sql.Types.BIGINT)
                    .param("external", item.externalId()).param("number", item.number()).param("title", left(item.title(), 500))
                    .param("state", item.state()).param("author", item.authorLogin(), java.sql.Types.VARCHAR)
                    .param("created", timestamp(item.createdAt())).param("updated", timestamp(item.updatedAt()))
                    .param("merged", timestamp(item.mergedAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("closed", timestamp(item.closedAt()), java.sql.Types.TIMESTAMP_WITH_TIMEZONE)
                    .param("epoch", epoch, java.sql.Types.BIGINT).query(Integer.class).single();
            inserted += change == 1 ? 1 : 0;
            updated += change == 2 ? 1 : 0;
        }
        return new Counts(0, items.size(), contributors.added(), 0, inserted, 0, updated);
    }

    private <T> ResolvedContributors resolve(List<T> items, Function<T, Contributor> author) {
        var ids = new HashMap<String, Long>();
        int added = 0;
        boolean profileChanged = false;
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
                ids.put(contributor.externalId(), inserted.get());
                continue;
            }
            var existing = jdbc.sql("""
                    WITH updated AS (
                        UPDATE contributors SET login = :login, avatar_url = :avatar, html_url = :url, bot = :bot
                        WHERE provider = 'github' AND external_id = :external
                          AND ROW(login, avatar_url, html_url, bot) IS DISTINCT FROM ROW(:login, :avatar, :url, :bot)
                        RETURNING id
                    )
                    SELECT id, true AS changed FROM updated
                    UNION ALL
                    SELECT id, false FROM contributors WHERE provider = 'github' AND external_id = :external
                      AND NOT EXISTS (SELECT 1 FROM updated)
                    """).param("external", contributor.externalId()).param("login", contributor.login())
                    .param("avatar", contributor.avatarUrl(), java.sql.Types.VARCHAR)
                    .param("url", contributor.htmlUrl(), java.sql.Types.VARCHAR)
                    .param("bot", contributor.bot()).query(ContributorUpdate.class).single();
            profileChanged |= existing.changed();
            ids.put(contributor.externalId(), existing.id());
        }
        if (profileChanged) {
            search.changed();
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

    enum Phase { METADATA, HEAD, COMMITS, PULLS, RECENT_PULLS, DONE }
    record Target(long id, String fullName, String provider, boolean active, boolean verifiedPublic) {}
    record PublicationCheck(long id, String fullName, String externalId, long publicationEpoch) {}
    record StatusView(boolean publicationApproved, OffsetDateTime publicVerifiedAt, Integer syncIntervalMinutes,
                      Boolean privateRepository, long uniqueCommits, long uniquePullRequests,
                      OffsetDateTime lastSuccessfulSyncAt, OffsetDateTime nextEligibleSyncAt, boolean schedulingEnabled) {}
    record Policy(OffsetDateTime startDate, int lookbackDays, int requestBudget, int pageBudget,
                  int recordBudget, int executionSeconds) {}
    record Plan(boolean backfill, Instant startDate, int lookbackDays, int requestBudget, int pageBudget,
                int recordBudget, int executionSeconds, Instant sliceStarted, int requests, int pages, int records) {
        int pageSize() { return Math.min(100, recordBudget); }
    }
    record Job(long id, long repositoryId, Phase phase, String nextUrl, Instant windowEnd, int attempts,
               String fullName, boolean active, Instant commitsSyncedThrough, Instant pullsSyncedThrough,
               Plan plan, String externalId, Long publicationEpoch, boolean publicationCurrent,
               Instant commitsWindowStart, Instant pullsWindowStart, boolean recent, UUID recentWorker) {
        Job(long id, long repositoryId, Phase phase, String nextUrl, Instant windowEnd, int attempts,
            String fullName, boolean active, Instant commitsSyncedThrough, Instant pullsSyncedThrough,
            Plan plan, String externalId, Long publicationEpoch, boolean publicationCurrent,
            Instant commitsWindowStart, Instant pullsWindowStart) {
            this(id, repositoryId, phase, nextUrl, windowEnd, attempts, fullName, active, commitsSyncedThrough,
                    pullsSyncedThrough, plan, externalId, publicationEpoch, publicationCurrent, commitsWindowStart,
                    pullsWindowStart, false, null);
        }
        Job(long id, long repositoryId, Phase phase, String nextUrl, Instant windowEnd, int attempts,
            String fullName, boolean active, Instant commitsSyncedThrough, Instant pullsSyncedThrough) {
            this(id, repositoryId, phase, nextUrl, windowEnd, attempts, fullName, active, commitsSyncedThrough,
                    pullsSyncedThrough, null, null, null, false, null, null);
        }
    }
    record Counts(int commits, int pulls, int contributors, int commitsInserted, int pullsInserted,
                  int commitsUpdated, int pullsUpdated) {
        Counts(int commits, int pulls, int contributors) {
            this(commits, pulls, contributors, 0, 0, 0, 0);
        }
        static final Counts NONE = new Counts(0, 0, 0);
    }
    record RunView(long id, long repositoryId, String status, String phase, String trigger,
                   OffsetDateTime queuedAtUtc, OffsetDateTime startedAtUtc, OffsetDateTime completedAtUtc,
                   int commitsIngested, int pullRequestsIngested, int contributorsAdded, boolean truncated,
                   String error, Long durationMs, OffsetDateTime retryAtUtc, OffsetDateTime commitsWindowStartUtc,
                   OffsetDateTime pullsWindowStartUtc, OffsetDateTime windowEndUtc, boolean backfill,
                   long requestsAttempted, long pagesCommitted,
                   long recordsReceived, long retries, long failures, long commitsInserted, long pullsInserted,
                   long commitsUpdated, long pullsUpdated, OffsetDateTime commitsCompletedAtUtc,
                   OffsetDateTime pullsCompletedAtUtc, OffsetDateTime provisionalObservedAt) {}
    private record ResolvedContributors(HashMap<String, Long> ids, int added) {
        Long id(Contributor contributor) {
            return contributor == null ? null : ids.get(contributor.externalId());
        }
    }
    private record ContributorUpdate(long id, boolean changed) {}
}
