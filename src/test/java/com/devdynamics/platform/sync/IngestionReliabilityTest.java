package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import com.devdynamics.platform.search.SearchRevision;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_RELIABILITY", matches = "true")
@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
class IngestionReliabilityTest {
    private static final int COMMITS = 6000;
    private static final int PULLS = 4000;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void recoversDeterministicWorkloadWithoutCountingRedelivery() throws Exception {
        String schema = "reliability_" + UUID.randomUUID().toString().replace("-", "");
        var source = new DriverManagerDataSource(System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + schema,
                System.getenv("DEVDYNAMICS_TEST_DB_USER"), System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).schemas(schema).load().migrate();
        var jdbc = JdbcClient.create(source);
        var tx = new TransactionTemplate(new JdbcTransactionManager(source));
        var meters = new SimpleMeterRegistry();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var store = new SyncStore(jdbc, new SearchRevision(jdbc), new SyncMetrics(meters));
            var fixture = new Source();
            var client = new GitHubClient(RestClient.builder().requestInterceptor(
                    (request, body, execution) -> fixture.respond(request.getURI())), "", new GitHubQuota(jdbc, meters));
            long id = repository(jdbc, "fixture/reliability");
            store.policy(id, new SyncStore.Policy(null, 4, 52, 50, 5000, 180));
            var first = workers.submit(() -> store.enqueue(id, true));
            var second = workers.submit(() -> store.enqueue(id, true));
            assertEquals(1, first.get(5, TimeUnit.SECONDS) + second.get(5, TimeUnit.SECONDS));
            var worker = new RepositorySync(store, client);
            tx.executeWithoutResult(status -> {
                jdbc.sql("SELECT pg_advisory_xact_lock(846734, 1)").query((rs, n) -> 1).single();
                try {
                    assertFalse(workers.submit(() -> step(tx, worker)).get(5, TimeUnit.SECONDS));
                } catch (Exception failed) {
                    throw new IllegalStateException(failed);
                }
            });

            long began = System.nanoTime();
            for (int i = 0; i < 3; i++) assertTrue(step(tx, worker)); // metadata, head and first activity page
            var initial = store.latest(id).orElseThrow();
            jdbc.sql("ALTER TABLE commits ADD CONSTRAINT fixture_rollback CHECK (sha <> '" + sha(155) + "')").update();
            assertTrue(step(tx, worker)); // repeated first page
            long recoveryStart = System.nanoTime();
            assertThrows(DataIntegrityViolationException.class, () -> step(tx, worker));
            assertEquals(100, store.status(id, false).orElseThrow().uniqueCommits());
            assertEquals(2, store.latest(id).orElseThrow().pagesCommitted());
            assertEquals(100, meters.get("devdynamics.sync.inserted").counter().count());
            assertEquals(100, meters.get("devdynamics.sync.duplicates").counter().count());
            jdbc.sql("ALTER TABLE commits DROP CONSTRAINT fixture_rollback").update();

            var restarted = new RepositorySync(store, client);
            assertEquals(initial.id(), store.latest(id).orElseThrow().id());
            Instant deadline = Instant.now().plusSeconds(120);
            SyncStore.RunView result;
            boolean transientSeen = false;
            boolean limitedSeen = false;
            int resumes = 0;
            do {
                boolean processed = step(tx, restarted);
                result = store.latest(id).orElseThrow();
                transientSeen |= result.status().equals("RETRYING");
                limitedSeen |= result.status().equals("RATE_LIMITED");
                if (result.status().equals("PAUSED")) {
                    store.changePause(id, false);
                    resumes++;
                } else if (!processed) {
                    Thread.sleep(100);
                }
            } while (result.completedAtUtc() == null && Instant.now().isBefore(deadline));
            long recoveryMs = elapsed(recoveryStart);
            assertEquals("SUCCEEDED", result.status(), result.error());
            assertTrue(resumes > 0 && transientSeen && limitedSeen);
            long missingCommits = jdbc.sql("""
                    SELECT count(*) FROM generate_series(1, 6000) i
                    LEFT JOIN commits c ON c.sha = lpad(to_hex(i), 40, '0') WHERE c.id IS NULL
                    """).query(Long.class).single();
            long missingPulls = jdbc.sql("""
                    SELECT count(*) FROM generate_series(1, 4000) i LEFT JOIN pull_requests p ON p.number = i WHERE p.id IS NULL
                    """).query(Long.class).single();
            long duplicates = jdbc.sql("""
                    SELECT (SELECT count(*) - count(DISTINCT (repository_id, sha)) FROM commits)
                         + (SELECT count(*) - count(DISTINCT (repository_id, number)) FROM pull_requests)
                    """).query(Long.class).single();
            long wrong = jdbc.sql("""
                    SELECT count(*) FROM pull_requests
                    WHERE (number = 1 AND (state <> 'closed' OR merged_at IS NULL OR title <> 'Final fixture update'))
                       OR (number <> 1 AND (state <> 'open' OR merged_at IS NOT NULL))
                    """).query(Long.class).single();
            var counts = store.status(id, false).orElseThrow();
            assertEquals(0, missingCommits + missingPulls + duplicates + wrong);
            assertEquals(COMMITS, counts.uniqueCommits());
            assertEquals(PULLS, counts.uniquePullRequests());
            assertEquals(1, result.pullsUpdated());
            assertEquals(COMMITS + PULLS, meters.get("devdynamics.sync.inserted").counter().count());

            long invalid = repository(jdbc, "fixture/rejected");
            store.enqueue(invalid, false);
            assertTrue(step(tx, restarted));
            assertEquals("FAILED", store.latest(invalid).orElseThrow().status());
            assertEquals(1, meters.get("devdynamics.sync.runs").tag("outcome", "failure").counter().count());
            var evidence = new LinkedHashMap<String, Object>();
            evidence.put("provenance", "deterministic GitHub-compatible responses through the production client and worker");
            evidence.put("expectedUniqueRecords", COMMITS + PULLS);
            evidence.put("persistedUniqueRecords", counts.uniqueCommits() + counts.uniquePullRequests());
            evidence.put("missingRecords", missingCommits + missingPulls);
            evidence.put("duplicateKeys", duplicates);
            evidence.put("incorrectFinalStates", wrong);
            evidence.put("unchangedRedeliveries", (long) meters.get("devdynamics.sync.duplicates").counter().count());
            evidence.put("retryCount", result.retries());
            evidence.put("terminalFailures", 1);
            evidence.put("successfulRuns", 1);
            evidence.put("terminalRuns", 2);
            evidence.put("recordCompletion", (COMMITS + PULLS - missingCommits - missingPulls) / (double) (COMMITS + PULLS));
            evidence.put("runSuccess", 0.5);
            evidence.put("requestsSent", fixture.requests);
            evidence.put("resumes", resumes);
            evidence.put("recoveryMsFromFirstRollback", recoveryMs);
            evidence.put("elapsedMs", elapsed(began));
            Files.write(Path.of("target/ingestion-reliability.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(evidence));
            System.out.println("RELIABILITY " + JSON.writeValueAsString(evidence));
        } finally {
            meters.close();
            jdbc.sql("DROP SCHEMA " + schema + " CASCADE").update();
        }
    }

    private static long repository(JdbcClient jdbc, String name) {
        return jdbc.sql("INSERT INTO tracked_repositories(full_name) VALUES (:name) RETURNING id")
                .param("name", name).query(Long.class).single();
    }

    private static boolean step(TransactionTemplate tx, RepositorySync worker) {
        return Boolean.TRUE.equals(tx.execute(status -> worker.processNext()));
    }

    private static long elapsed(long start) {
        return Duration.ofNanos(System.nanoTime() - start).toMillis();
    }

    private static String sha(int n) { return "%040x".formatted(n); }

    private static final class Source {
        private final Instant date = Instant.now().minus(Duration.ofDays(1)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        private boolean failedOnce;
        private boolean limitedOnce;
        private int requests;

        MockClientHttpResponse respond(URI uri) throws java.io.IOException {
            if (++requests > 125) throw new AssertionError("Fixture request limit");
            String path = uri.getPath();
            var query = UriComponentsBuilder.fromUri(uri).build().getQueryParams();
            String raw = query.getFirst("page");
            int page = raw == null ? 1 : Integer.parseInt(raw);
            if (path.endsWith("/rejected")) return reply(HttpStatus.NOT_FOUND, "{}");
            if (path.endsWith("/reliability")) return reply(HttpStatus.OK, """
                    {"id":123,"private":false,"default_branch":"main"}
                    """);
            if ("1".equals(query.getFirst("per_page"))) return reply(HttpStatus.OK, "[{\"sha\":\"" + sha(1) + "\"}]");
            boolean commits = path.endsWith("/commits");
            if (commits && page == 4 && !failedOnce) {
                failedOnce = true;
                return reply(HttpStatus.SERVICE_UNAVAILABLE, "{}");
            }
            if (commits && page == 7 && !limitedOnce) {
                limitedOnce = true;
                var limited = reply(HttpStatus.TOO_MANY_REQUESTS, "{}");
                limited.getHeaders().set("Retry-After", "2");
                return limited;
            }
            int actual = commits && page > 1 ? page - 1 : page;
            var rows = JSON.createArrayNode();
            int size = !commits && page == 41 ? 0 : 100;
            for (int slot = 1; slot <= size; slot++) {
                int item = ((actual - 1) * 100) + slot;
                if (commits) {
                    var row = rows.addObject().put("sha", sha(item)).putObject("commit");
                    row.put("message", "Synthetic change").putObject("author").put("name", "Fixture").put("date", date.toString());
                } else {
                    pull(rows, item, false);
                }
            }
            int last = commits ? 61 : 41;
            if (!commits && page == 41) {
                pull(rows, 1, true);
                pull(rows, 1, false);
            }
            var response = reply(HttpStatus.OK, JSON.writeValueAsString(rows));
            if (page < last) response.getHeaders().set("Link",
                    "<https://api.github.com" + path + "?per_page=100&page=" + (page + 1) + ">; rel=\"next\"");
            return response;
        }

        private void pull(ArrayNode rows, int number, boolean updated) {
            var row = rows.addObject().put("id", number).put("number", number);
            row.put("title", updated ? "Final fixture update" : "Initial fixture");
            row.put("state", updated ? "closed" : "open").put("created_at", date.toString())
                    .put("updated_at", (updated ? date.plusSeconds(60) : date).toString());
            if (updated) row.put("merged_at", date.plusSeconds(60).toString());
            else row.putNull("merged_at");
        }

        private static MockClientHttpResponse reply(HttpStatus status, String body) {
            var response = new MockClientHttpResponse(body.getBytes(java.nio.charset.StandardCharsets.UTF_8), status);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getHeaders().set("X-RateLimit-Resource", "core");
            response.getHeaders().set("X-RateLimit-Remaining", "500");
            response.getHeaders().set("X-RateLimit-Reset", Long.toString(Instant.now().plusSeconds(3600).getEpochSecond()));
            return response;
        }
    }
}
