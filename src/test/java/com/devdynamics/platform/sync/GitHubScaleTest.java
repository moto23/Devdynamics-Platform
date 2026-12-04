package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import com.devdynamics.platform.search.SearchRevision;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
class GitHubScaleTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_SCALE_MODE", matches = "expansion")
    void expandWithSharedAnonymousBudget() throws Exception {
        var candidates = List.of(new Candidate("spring-projects/spring-boot", 14),
                new Candidate("spring-projects/spring-framework", 14), new Candidate("angular/angular", 10),
                new Candidate("micrometer-metrics/micrometer", 21), new Candidate("prometheus/prometheus", 14),
                new Candidate("grafana/grafana", 5));
        try (var lab = new Lab(40, "")) {
            var entries = new ArrayList<Map<String, Object>>();
            Instant started = Instant.now();
            for (var candidate : candidates) {
                long id = lab.repository(candidate.name());
                lab.store.publication(id, true);
                lab.store.policy(id, new SyncStore.Policy(null, candidate.days(), 7, 5, 500, 180));
                lab.store.enqueue(id, true);
            }
            lab.drain(47);
            long commits = 0, pulls = 0, completed = 0;
            for (var candidate : candidates) {
                long id = lab.jdbc.sql("SELECT id FROM tracked_repositories WHERE full_name = :name")
                        .param("name", candidate.name()).query(Long.class).single();
                var run = lab.store.latest(id).orElseThrow();
                var counts = lab.store.status(id, false).orElseThrow();
                assertEquals(counts.uniqueCommits(), run.commitsInserted());
                assertEquals(counts.uniquePullRequests(), run.pullsInserted());
                boolean complete = run.status().equals("SUCCEEDED");
                completed += complete ? 1 : 0;
                if (complete) {
                    commits += counts.uniqueCommits();
                    pulls += counts.uniquePullRequests();
                }
                var entry = new java.util.LinkedHashMap<String, Object>();
                entry.put("repository", candidate.name());
                entry.put("status", run.status());
                entry.put("commits", counts.uniqueCommits());
                entry.put("pulls", counts.uniquePullRequests());
                entry.put("windowStart", run.commitsWindowStartUtc());
                entry.put("windowEnd", run.windowEndUtc());
                entry.put("requests", run.requestsAttempted());
                entry.put("durationMs", run.durationMs());
                entry.put("retries", run.retries());
                entry.put("failures", run.failures());
                entry.put("commitChecksum", lab.checksum(id, true));
                entry.put("pullChecksum", lab.checksum(id, false));
                entry.put("observed", lab.jdbc.sql("""
                        SELECT c.first_commit, c.last_commit, p.first_pull, p.last_pull
                        FROM (SELECT min(committed_at) AS first_commit, max(committed_at) AS last_commit
                              FROM commits WHERE repository_id = :id) c
                        CROSS JOIN (SELECT min(created_at) AS first_pull, max(created_at) AS last_pull
                                    FROM pull_requests WHERE repository_id = :id) p
                        """).param("id", id).query(Coverage.class).single());
                entries.add(entry);
            }
            var sizes = lab.jdbc.sql("""
                    SELECT pg_database_size(current_database()) AS database_bytes,
                           pg_table_size('commits') + pg_table_size('pull_requests') AS activity_table_bytes,
                           pg_indexes_size('commits') + pg_indexes_size('pull_requests') AS activity_index_bytes
                    """).query(Storage.class).single();
            int sharedShas = lab.jdbc.sql("""
                    SELECT count(*) FROM (SELECT sha FROM commits GROUP BY sha HAVING count(*) > 1) duplicates
                    """).query(Integer.class).single();
            assertEquals(0, lab.duplicateKeys());
            assertTrue(completed > 0, "at least one repository must complete within the shared budget");
            lab.report("expansion", Map.of("completedRepositories", completed, "completedCommits", commits,
                    "completedPulls", pulls, "requests", lab.requests.get(), "elapsedMs", elapsed(started),
                    "crossRepositoryShas", sharedShas, "duplicateKeys", 0, "storage", sizes, "repositories", entries));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_SCALE_MODE", matches = "comparison")
    void comparesRealPullPassesOverOneFrozenWindow() throws Exception {
        String token = System.getenv().getOrDefault("DEVDYNAMICS_SCALE_READ_TOKEN", "");
        try (var lab = new Lab(60, token)) {
            long id = lab.repository("micrometer-metrics/micrometer");
            var prior = OffsetDateTime.now(ZoneOffset.UTC).minusDays(4).withNano(0);
            lab.jdbc.sql("UPDATE tracked_repositories SET pulls_synced_through = :prior WHERE id = :id")
                    .param("prior", prior).param("id", id).update();
            lab.store.policy(id, new SyncStore.Policy(null, 4, 9, 7, 700, 180));
            lab.store.enqueue(id, false, "recent");
            Instant began = Instant.now();
            lab.drain(10);
            var fast = lab.store.latest(id).orElseThrow();
            long fastMs = elapsed(began);
            assertEquals("PROVISIONAL", fast.status(), fast.error());
            assertEquals(prior.toInstant(), lab.pullWatermark(id).toInstant());
            assertEquals(fast.windowEndUtc(), fast.provisionalObservedAt());
            String expected = lab.checksum(id, false);
            long fastCount = lab.store.status(id, false).orElseThrow().uniquePullRequests();
            assertTrue(fastCount > 0);

            // Rebuild the PR set from the independent creation-order feed under the same bounds.
            lab.jdbc.sql("DELETE FROM pull_requests WHERE repository_id = :id").param("id", id).update();
            lab.store.enqueue(id, false);
            var stable = lab.store.latest(id).orElseThrow();
            String resource = lab.jdbc.sql("SELECT external_id FROM tracked_repositories WHERE id = :id")
                    .param("id", id).query(String.class).single();
            lab.jdbc.sql("""
                    UPDATE sync_runs SET phase = 'PULLS', next_url = :next, window_end = :end, pulls_window_start = :start
                    WHERE id = :id
                    """).param("next", lab.github.pullsUrl(resource, 100, false).toString())
                    .param("start", fast.pullsWindowStartUtc()).param("end", fast.windowEndUtc()).param("id", stable.id()).update();
            began = Instant.now();
            lab.drain(75);
            var authoritative = lab.store.latest(id).orElseThrow();
            assertEquals("SUCCEEDED", authoritative.status(), authoritative.error());
            assertEquals(fast.windowEndUtc().toInstant(), lab.pullWatermark(id).toInstant());
            assertEquals(fastCount, authoritative.pullsInserted());
            assertEquals(expected, lab.checksum(id, false));
            assertEquals(0, lab.duplicateKeys());
            lab.report("comparison", Map.ofEntries(Map.entry("repository", "micrometer-metrics/micrometer"),
                    Map.entry("start", fast.pullsWindowStartUtc()), Map.entry("end", fast.windowEndUtc()),
                    Map.entry("pullsInBoth", fastCount), Map.entry("checksum", expected),
                    Map.entry("recentRequests", fast.requestsAttempted()), Map.entry("recentPullPages", fast.pagesCommitted()),
                    Map.entry("creationOrderPullPages", authoritative.pagesCommitted()),
                    Map.entry("recentElapsedMs", fastMs), Map.entry("creationElapsedMs", elapsed(began)),
                    Map.entry("requests", lab.requests.get()), Map.entry("duplicateKeys", 0),
                    Map.entry("retries", fast.retries() + authoritative.retries()),
                    Map.entry("failures", fast.failures() + authoritative.failures())));
        }
    }

    private record Candidate(String name, int days) {}

    @Test
    @EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_SCALE_MODE", matches = "phase5b")
    void expandOnePublicRepository() throws Exception {
        var candidates = Map.of("spring-boot", new Candidate("spring-projects/spring-boot", 175),
                "spring-framework", new Candidate("spring-projects/spring-framework", 650),
                "angular", new Candidate("angular/angular", 170),
                "micrometer", new Candidate("micrometer-metrics/micrometer", 450),
                "prometheus", new Candidate("prometheus/prometheus", 210),
                "grafana", new Candidate("grafana/grafana", 29));
        var candidate = java.util.Objects.requireNonNull(candidates.get(System.getenv("DEVDYNAMICS_SCALE_REPOSITORY")));
        String token = System.getenv().getOrDefault("DEVDYNAMICS_SCALE_READ_TOKEN", "");
        assertTrue(!token.isBlank(), "Phase 5B requires the disposable read-only Actions token");
        int ceiling = 85;
        try (var lab = new Lab(ceiling, "", token)) {
            long id = lab.repository(candidate.name());
            lab.store.publication(id, true);
            lab.store.policy(id, new SyncStore.Policy(null, candidate.days(), 9, 7, 700, 90));
            assertEquals(1, lab.store.enqueue(id, true));
            assertEquals(0, lab.store.enqueue(id, true));
            Instant started = Instant.now();
            int resumes = 0;
            for (int tick = 0; tick < 125 && lab.requests.get() < ceiling && elapsed(started) < 150_000; tick++) {
                if (Boolean.TRUE.equals(lab.tx.execute(status -> lab.worker.processNext()))) continue;
                var checkpoint = lab.store.latest(id).orElseThrow();
                if (!"PAUSED".equals(checkpoint.status()) || !"Slice budget reached.".equals(checkpoint.error())) break;
                lab.store.changePause(id, false);
                lab.worker = new RepositorySync(lab.store, lab.github);
                resumes++;
            }
            long duration = elapsed(started);
            var run = lab.store.latest(id).orElseThrow();
            var counts = lab.store.status(id, false).orElseThrow();
            var evidence = new java.util.LinkedHashMap<String, Object>();
            evidence.put("repository", candidate.name());
            evidence.put("status", run.status());
            evidence.put("phase", run.phase());
            evidence.put("commits", counts.uniqueCommits());
            evidence.put("pulls", counts.uniquePullRequests());
            evidence.put("windowStart", run.commitsWindowStartUtc());
            evidence.put("windowEnd", run.windowEndUtc());
            evidence.put("commitCoverageCompleted", run.commitsCompletedAtUtc());
            evidence.put("pullCoverageCompleted", run.pullsCompletedAtUtc());
            evidence.put("requests", lab.requests.get());
            evidence.put("pages", run.pagesCommitted());
            evidence.put("elapsedMs", duration);
            evidence.put("retries", run.retries());
            evidence.put("failures", run.failures());
            evidence.put("checkpointResumes", resumes);
            evidence.put("duplicateKeys", lab.duplicateKeys());
            evidence.put("commitChecksum", lab.checksum(id, true));
            evidence.put("pullChecksum", lab.checksum(id, false));
            lab.report("phase5b", evidence);
            assertEquals(counts.uniqueCommits(), run.commitsInserted());
            assertEquals(counts.uniquePullRequests(), run.pullsInserted());
            assertEquals(0, lab.duplicateKeys());
            assertEquals("SUCCEEDED", run.status(), "bounded historical coverage did not complete");
            assertTrue(run.commitsCompletedAtUtc() != null && run.pullsCompletedAtUtc() != null);
            assertTrue(counts.uniqueCommits() > 0 && counts.uniquePullRequests() > 0 && resumes > 0);
        }
    }

    private record Storage(long databaseBytes, long activityTableBytes, long activityIndexBytes) {}
    private record Coverage(OffsetDateTime firstCommit, OffsetDateTime lastCommit,
                            OffsetDateTime firstPull, OffsetDateTime lastPull) {}

    private static long elapsed(Instant start) {
        return Duration.between(start, Instant.now()).toMillis();
    }

    private static final class Lab implements AutoCloseable {
        private final String schema = "devdynamics_scale_" + UUID.randomUUID().toString().replace("-", "");
        private final JdbcClient jdbc;
        private final TransactionTemplate tx;
        private final SyncStore store;
        private final GitHubClient github;
        private final AtomicInteger requests = new AtomicInteger();
        private RepositorySync worker;

        Lab(int ceiling, String token) {
            this(ceiling, token, "");
        }

        Lab(int ceiling, String token, String transportToken) {
            var source = new DriverManagerDataSource(System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + schema,
                    System.getenv("DEVDYNAMICS_TEST_DB_USER"), System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
            Flyway.configure().dataSource(source).schemas(schema).load().migrate();
            jdbc = JdbcClient.create(source);
            tx = new TransactionTemplate(new JdbcTransactionManager(source));
            store = new SyncStore(jdbc, new SearchRevision(jdbc), mock(SyncMetrics.class));
            github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
                assertTrue(requests.incrementAndGet() <= ceiling, "GitHub request ceiling");
                if (!transportToken.isBlank()) {
                    // CI-only transport credentials leave the production public-only path and its visibility checks intact.
                    var uri = request.getURI();
                    assertTrue("https".equals(uri.getScheme()) && "api.github.com".equals(uri.getRawAuthority())
                            && request.getMethod() == org.springframework.http.HttpMethod.GET);
                    request.getHeaders().setBearerAuth(transportToken);
                }
                return execution.execute(request, body);
            }), token, new GitHubQuota(jdbc));
            worker = new RepositorySync(store, github);
        }

        long repository(String name) {
            return jdbc.sql("INSERT INTO tracked_repositories (full_name) VALUES (:name) RETURNING id")
                    .param("name", name).query(Long.class).single();
        }

        void drain(int ticks) {
            for (int tick = 0; tick < ticks; tick++) {
                if (Boolean.TRUE.equals(tx.execute(status -> worker.processNext()))) continue;
                var paused = jdbc.sql("SELECT repository_id FROM sync_runs WHERE status = 'PAUSED' AND completed_at IS NULL")
                        .query(Long.class).list();
                if (paused.isEmpty()) return;
                paused.forEach(id -> store.changePause(id, false));
                worker = new RepositorySync(store, github);
            }
        }

        OffsetDateTime pullWatermark(long id) {
            return jdbc.sql("SELECT pulls_synced_through FROM tracked_repositories WHERE id = :id")
                    .param("id", id).query(OffsetDateTime.class).single();
        }

        String checksum(long id, boolean commits) {
            String sql = commits
                    ? "SELECT md5(coalesce(string_agg(sha, ',' ORDER BY sha), '')) FROM commits WHERE repository_id = :id"
                    : "SELECT md5(coalesce(string_agg(number::text, ',' ORDER BY number), '')) FROM pull_requests WHERE repository_id = :id";
            return jdbc.sql(sql).param("id", id).query(String.class).single();
        }

        int duplicateKeys() {
            return jdbc.sql("""
                    SELECT (SELECT count(*) - count(DISTINCT (repository_id, sha)) FROM commits)
                         + (SELECT count(*) - count(DISTINCT (repository_id, number)) FROM pull_requests)
                    """).query(Integer.class).single();
        }

        void report(String type, Map<String, Object> fields) throws Exception {
            var mapper = JsonMapper.builder().findAndAddModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
            Files.write(Path.of("target/github-" + type + ".json"),
                    mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(fields));
            System.out.println("SCALE " + type + " " + mapper.writeValueAsString(fields));
        }

        @Override
        public void close() {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }
}
