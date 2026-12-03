package com.devdynamics.platform.analytics;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.analytics.AnalyticsQueries.CommitTrend;
import com.devdynamics.platform.analytics.AnalyticsQueries.Filters;
import com.devdynamics.platform.analytics.AnalyticsQueries.PrCycle;
import com.devdynamics.platform.analytics.AnalyticsQueries.Summary;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api/public")
class PublicGitHubController {
    private final AnalyticsQueries analytics;
    private final JdbcClient jdbc;

    PublicGitHubController(AnalyticsQueries analytics, JdbcClient jdbc) {
        this.analytics = analytics;
        this.jdbc = jdbc;
    }

    @GetMapping("/repositories")
    List<RepositoryLink> repositories(@RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset,
                                      @RequestParam(defaultValue = "25") @Min(1) @Max(100) int size) {
        return jdbc.sql("""
                SELECT full_name, 'https://github.com/' || full_name AS url
                FROM public_github_repositories ORDER BY full_name LIMIT :size OFFSET :offset
                """).param("size", size).param("offset", offset).query(RepositoryLink.class).list();
    }

    @GetMapping("/analytics/summary")
    Summary summary(@RequestParam(required = false) @Size(max = 140) String repository,
                    @RequestParam(required = false) Instant startDate,
                    @RequestParam(required = false) Instant endDate) {
        return analytics.summary(filters(repository, startDate, endDate), true);
    }

    @GetMapping("/analytics/commit-trends")
    List<CommitTrend> commits(@RequestParam(required = false) @Size(max = 140) String repository,
                              @RequestParam(required = false) Instant startDate,
                              @RequestParam(required = false) Instant endDate) {
        return analytics.commitTrends(filters(repository, startDate, endDate), true);
    }

    @GetMapping("/analytics/pr-cycle-time")
    List<PrCycle> pulls(@RequestParam(required = false) @Size(max = 140) String repository,
                        @RequestParam(required = false) Instant startDate,
                        @RequestParam(required = false) Instant endDate) {
        return analytics.prCycle(filters(repository, startDate, endDate), true);
    }

    @GetMapping("/search")
    List<ActivityLink> search(@RequestParam @Pattern(regexp = "[0-9a-fA-F]{1,64}") String q,
                              @RequestParam @Size(min = 1, max = 140) String repository,
                              @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset,
                              @RequestParam(defaultValue = "25") @Min(1) @Max(100) int size) {
        // Deliberately query PostgreSQL on every request so index lag cannot bypass publication revocation.
        return jdbc.sql("""
                WITH allowed AS (
                    SELECT id, full_name, publication_epoch FROM public_github_repositories WHERE full_name = :repository
                ), matches AS (
                    SELECT 'commit' AS type, c.sha AS reference, c.committed_at AS occurred_at, r.full_name,
                           'https://github.com/' || r.full_name || '/commit/' || c.sha AS url
                    FROM commits c JOIN allowed r ON r.id = c.repository_id AND r.publication_epoch = c.publication_epoch
                    WHERE c.sha LIKE :prefix
                    UNION ALL
                    SELECT 'pull-request', p.number::text, p.updated_at, r.full_name,
                           'https://github.com/' || r.full_name || '/pull/' || p.number
                    FROM pull_requests p JOIN allowed r ON r.id = p.repository_id AND r.publication_epoch = p.publication_epoch
                    WHERE p.number::text = :reference
                )
                SELECT * FROM matches ORDER BY occurred_at DESC, type, reference LIMIT :size OFFSET :offset
                """).param("repository", repository.toLowerCase(Locale.ROOT)).param("prefix", q.toLowerCase(Locale.ROOT) + "%")
                .param("reference", q).param("size", size).param("offset", offset).query(ActivityLink.class).list();
    }

    private static Filters filters(String repository, Instant start, Instant end) {
        Instant rangeEnd = end == null ? Instant.now() : end;
        Instant rangeStart = start == null ? rangeEnd.minus(30, ChronoUnit.DAYS) : start;
        if (rangeStart.isAfter(rangeEnd) || rangeStart.plus(366, ChronoUnit.DAYS).isBefore(rangeEnd)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use a date range of at most 366 days.");
        }
        return new Filters(rangeStart, rangeEnd, repository, null, false, false);
    }

    record RepositoryLink(String fullName, String url) {}
    record ActivityLink(String type, String reference, OffsetDateTime occurredAt, String fullName, String url) {}
}
