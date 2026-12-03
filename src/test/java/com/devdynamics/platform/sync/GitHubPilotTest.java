package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import com.devdynamics.platform.analytics.PublicSnapshot;
import com.devdynamics.platform.analytics.QueryMeasurements;
import com.devdynamics.platform.search.SearchRevision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
class GitHubPilotTest {
    private static final String REPO = "micrometer-metrics/micrometer";
    private static final int REQUEST_CEILING = 60;
    private static final int SLICE_REQUESTS = 9;

    @Test
    @EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_RUN_GITHUB_PILOT", matches = "true")
    void resumesLiveIncrementalTraversalAndExportsTheVerifiedDatabase() throws Exception {
        String schema = "devdynamics_pilot_" + UUID.randomUUID().toString().replace("-", "");
        var dataSource = new DriverManagerDataSource(System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + schema,
                System.getenv("DEVDYNAMICS_TEST_DB_USER"), System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        var jdbc = JdbcClient.create(dataSource);
        var manager = new JdbcTransactionManager(dataSource);
        var transactions = new TransactionTemplate(manager);
        var requests = new AtomicInteger();
        var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertTrue(requests.incrementAndGet() <= REQUEST_CEILING, "Anonymous pilot request ceiling");
            return execution.execute(request, body);
        });
        var github = new GitHubClient(builder.clone(), "");
        var store = new SyncStore(jdbc, new SearchRevision(jdbc), mock(SyncMetrics.class));
        Instant began = Instant.now();
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).load().migrate();
            var prior = OffsetDateTime.now(ZoneOffset.UTC).minusDays(4).withNano(0);
            long id = jdbc.sql("""
                    INSERT INTO tracked_repositories (provider, full_name, commits_synced_through, pulls_synced_through)
                    VALUES ('github', :name, :prior, :prior) RETURNING id
                    """).param("name", REPO).param("prior", prior).query(Long.class).single();
            store.publication(id, true);
            store.policy(id, new SyncStore.Policy(null, 30, SLICE_REQUESTS, 7, 700, 180));
            store.enqueue(id, false);
            var worker = new RepositorySync(store, github);
            assertTrue(step(transactions, worker));
            var started = store.latest(id).orElseThrow();
            Instant start = started.pullsWindowStartUtc().toInstant();
            Instant end = started.windowEndUtc().toInstant();
            var oracle = recentPulls(builder, start, end);
            assertTrue(oracle.size() >= 2, "The verification interval needs at least two observed PRs");

            var examples = oracle.values().iterator();
            var unchanged = pull(examples.next(), 0);
            var outdated = pull(examples.next(), 1);
            transactions.executeWithoutResult(status -> store.savePulls(id, List.of(unchanged, outdated), 1L));

            int resumes = 0;
            long previousRequests = 0;
            SyncStore.RunView run;
            while (true) {
                for (int tick = 0; tick <= SLICE_REQUESTS && step(transactions, worker); tick++) {
                    // The worker commits an independently resumable page on each call.
                }
                run = store.latest(id).orElseThrow();
                assertTrue(run.requestsAttempted() - previousRequests <= SLICE_REQUESTS);
                previousRequests = run.requestsAttempted();
                if (!"PAUSED".equals(run.status())) break;
                assertTrue(++resumes <= 9 && "PULLS".equals(run.phase()), "Unexpected paused phase or slice count");
                assertEquals(prior.toInstant(), watermark(jdbc, id, false));
                String checkpoint = checkpoint(jdbc, run.id());
                assertNotNull(checkpoint);
                store.changePause(id, false);
                worker = new RepositorySync(store, github);
                assertEquals(run.id(), store.latest(id).orElseThrow().id());
                assertEquals(checkpoint, checkpoint(jdbc, run.id()));
            }
            long newCommits = store.status(id, false).orElseThrow().uniqueCommits();
            var storedPulls = jdbc.sql("SELECT number FROM pull_requests WHERE repository_id = :id ORDER BY number")
                    .param("id", id).query(Integer.class).list();
            long unchangedPulls = run.pullRequestsIngested() - run.pullsInserted() - run.pullsUpdated();
            System.out.printf("PILOT resume repository=%s from=%s to=%s status=%s resumes=%d requests=%d workerRequests=%d "
                    + "elapsedMs=%d commits=%d pulls=%d pullInserted=%d pullUpdated=%d pullUnchanged=%d retries=%d failures=%d%n",
                    REPO, start, end, run.status(), resumes, requests.get(), run.requestsAttempted(),
                    Duration.between(began, Instant.now()).toMillis(), newCommits, storedPulls.size(), run.pullsInserted(),
                    run.pullsUpdated(), unchangedPulls, run.retries(), run.failures());
            assertEquals("SUCCEEDED", run.status(), run.error());
            assertTrue(resumes > 0);
            assertEquals(end, watermark(jdbc, id, false));
            assertEquals(end, watermark(jdbc, id, true));
            assertEquals(oracle.keySet().stream().sorted().toList(), storedPulls);
            assertEquals(storedPulls.size() - 2, run.pullsInserted());
            assertEquals(1, run.pullsUpdated());
            assertEquals(1, unchangedPulls);
            assertEquals(newCommits, run.commitsInserted());
            assertEquals(requests.get() - 1, run.requestsAttempted());

            var json = JsonMapper.builder().findAndAddModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
            var read = new TransactionTemplate(manager);
            read.setReadOnly(true);
            read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            byte[] bytes = read.execute(status -> new PublicSnapshot(jdbc, json).export());
            assertNotNull(bytes);
            var snapshot = json.readTree(bytes);
            assertEquals(REPO, snapshot.at("/repositories/0/fullName").asText());
            assertEquals(newCommits, snapshot.at("/repositories/0/totals/commits").asLong());
            String output = System.getenv("DEVDYNAMICS_SNAPSHOT_OUTPUT");
            if (output != null && !output.isBlank()) Files.write(Path.of(output), bytes);
            System.out.printf("PILOT exported bytes=%d expiresAt=%s%n", bytes.length, snapshot.path("expiresAt").asText());
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_REFRESH_PREVIEW", matches = "true")
    void refreshOnlyTheDisposablePreviewSnapshot() throws Exception {
        boolean benchmark = "true".equals(System.getenv("DEVDYNAMICS_GENUINE_QUERY_SAMPLE"));
        String schema = "devdynamics_preview_" + UUID.randomUUID().toString().replace("-", "");
        var source = new DriverManagerDataSource(System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + schema,
                System.getenv("DEVDYNAMICS_TEST_DB_USER"), System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        var jdbc = JdbcClient.create(source);
        var manager = new JdbcTransactionManager(source);
        var write = new TransactionTemplate(manager);
        var requests = new AtomicInteger();
        var github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertTrue(requests.incrementAndGet() <= SLICE_REQUESTS);
            return execution.execute(request, body);
        }), "");
        var store = new SyncStore(jdbc, new SearchRevision(jdbc), mock(SyncMetrics.class));
        try {
            var config = Flyway.configure().dataSource(source).schemas(schema);
            if (benchmark) config.target("6");
            config.load().migrate();
            long id = jdbc.sql("INSERT INTO tracked_repositories (full_name) VALUES (:name) RETURNING id")
                    .param("name", REPO).query(Long.class).single();
            store.publication(id, true);
            store.policy(id, new SyncStore.Policy(null, 4, SLICE_REQUESTS, 7, 700, 120));
            store.enqueue(id, true);
            var worker = new RepositorySync(store, github);
            for (int tick = 0; tick <= SLICE_REQUESTS && step(write, worker); tick++) {
                // One atomic page per worker step.
            }
            var run = store.latest(id).orElseThrow();
            assertEquals("SUCCEEDED", run.status(), run.error());
            assertTrue(run.commitsInserted() > 0 && run.pullsInserted() > 0);
            var json = JsonMapper.builder().findAndAddModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
            var read = new TransactionTemplate(manager);
            read.setReadOnly(true);
            read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            byte[] bytes = read.execute(status -> new PublicSnapshot(jdbc, json).export());
            assertNotNull(bytes);
            var snapshot = json.readTree(bytes);
            assertEquals(REPO, snapshot.at("/repositories/0/fullName").asText());
            if (benchmark) {
                var queries = Map.of("commits-head", """
                        SELECT a.id, a.committed_at FROM commits a JOIN public_github_repositories p
                          ON p.id = a.repository_id AND p.publication_epoch = a.publication_epoch
                        ORDER BY a.committed_at DESC, a.id DESC LIMIT 25
                        """, "pulls-head", """
                        SELECT a.id, a.updated_at FROM pull_requests a JOIN public_github_repositories p
                          ON p.id = a.repository_id AND p.publication_epoch = a.publication_epoch
                        ORDER BY a.updated_at DESC, a.id DESC LIMIT 25
                        """);
                var evidence = new LinkedHashMap<String, Object>();
                evidence.put("dataset", Map.of("repository", REPO, "requestStart", run.commitsWindowStartUtc(),
                        "requestEnd", run.windowEndUtc(), "commits", run.commitsInserted(), "pulls", run.pullsInserted(),
                        "requests", requests.get()));
                evidence.put("warmup", QueryMeasurements.WARMUP);
                evidence.put("samplesPerQuery", QueryMeasurements.SAMPLES);
                evidence.put("concurrency", 1);
                try (var connection = source.getConnection(); var statement = connection.createStatement()) {
                    statement.execute("ANALYZE");
                    evidence.put("before", QueryMeasurements.measure(statement, queries, "genuine-V6"));
                    Flyway.configure().dataSource(source).schemas(schema).load().migrate();
                    statement.execute("ANALYZE");
                    evidence.put("after", QueryMeasurements.measure(statement, queries, "genuine-V7"));
                }
                Files.write(Path.of("target/genuine-query-benchmark.json"),
                        json.writerWithDefaultPrettyPrinter().writeValueAsBytes(evidence));
                System.out.println("GENUINE_DATASET " + json.writeValueAsString(evidence.get("dataset")));
            } else {
                Files.write(Path.of(System.getenv("DEVDYNAMICS_SNAPSHOT_OUTPUT")), bytes);
            }
            System.out.printf("PREVIEW commits=%d pulls=%d requests=%d bytes=%d expiresAt=%s%n",
                    run.commitsInserted(), run.pullsInserted(), requests.get(), bytes.length, snapshot.path("expiresAt").asText());
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private static LinkedHashMap<Integer, JsonNode> recentPulls(RestClient.Builder builder, Instant start, Instant end) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(Duration.ofSeconds(15));
        var list = builder.clone().requestFactory(factory).build().get().uri(URI.create("https://api.github.com/repos/" + REPO
                + "/pulls?state=all&sort=updated&direction=desc&per_page=100"))
                .header("Accept", "application/vnd.github+json").header("User-Agent", "DevDynamics-Pilot")
                .header("X-GitHub-Api-Version", "2026-03-10").retrieve().body(JsonNode.class);
        assertNotNull(list);
        assertTrue(list.isArray() && list.size() > 0);
        var expected = new LinkedHashMap<Integer, JsonNode>();
        for (JsonNode row : list) {
            Instant updated = time(row, "updated_at");
            if (!updated.isBefore(start) && !updated.isAfter(end) && !time(row, "created_at").isAfter(end)) {
                expected.put(row.path("number").asInt(), row);
            }
        }
        assertTrue(time(list.get(list.size() - 1), "updated_at").isBefore(start), "Pilot oracle page must cover the full window");
        return expected;
    }

    private static GitHubClient.PullRequest pull(JsonNode row, long secondsOlder) {
        JsonNode user = row.path("user");
        var contributor = user.isObject() ? new GitHubClient.Contributor(user.path("id").asText(),
                user.path("login").asText(), user.path("avatar_url").asText(null), user.path("html_url").asText(null),
                "Bot".equals(user.path("type").asText())) : null;
        return new GitHubClient.PullRequest(row.path("id").asText(), row.path("number").asInt(), row.path("title").asText(),
                row.path("state").asText(), user.path("login").asText(null), time(row, "created_at"),
                time(row, "updated_at").minusSeconds(secondsOlder), time(row, "merged_at"), time(row, "closed_at"), contributor);
    }

    private static Instant time(JsonNode row, String key) {
        String value = row.path(key).asText(null);
        return value == null ? null : Instant.parse(value);
    }

    private static Instant watermark(JdbcClient jdbc, long id, boolean commits) {
        String field = commits ? "commits_synced_through" : "pulls_synced_through";
        return jdbc.sql("SELECT " + field + " FROM tracked_repositories WHERE id = :id")
                .param("id", id).query(OffsetDateTime.class).single().toInstant();
    }

    private static String checkpoint(JdbcClient jdbc, long run) {
        return jdbc.sql("SELECT next_url FROM sync_runs WHERE id = :id").param("id", run).query(String.class).single();
    }

    private static boolean step(TransactionTemplate transactions, RepositorySync worker) {
        return Boolean.TRUE.equals(transactions.execute(status -> worker.processNext()));
    }
}
