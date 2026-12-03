package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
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

@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_RUN_GITHUB_PILOT", matches = "true")
class GitHubPilotTest {
    private static final String REPOSITORY = "micrometer-metrics/micrometer";
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-11-23T00:00:00Z");
    private static final int BACKFILL_REQUESTS = 14;
    private static final int INCREMENTAL_REQUESTS = 9;

    @Test
    void boundedBackfillReplayAndIncrementalSyncAgainstGitHub() {
        String schema = "devdynamics_pilot_" + UUID.randomUUID().toString().replace("-", "");
        var dataSource = new DriverManagerDataSource(System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + schema,
                System.getenv("DEVDYNAMICS_TEST_DB_USER"), System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        var jdbc = JdbcClient.create(dataSource);
        var transactions = new TransactionTemplate(new JdbcTransactionManager(dataSource));
        var requests = new AtomicInteger();
        var github = new GitHubClient(RestClient.builder().requestInterceptor((request, body, execution) -> {
            assertTrue(requests.incrementAndGet() <= BACKFILL_REQUESTS + INCREMENTAL_REQUESTS);
            return execution.execute(request, body);
        }), "");
        var store = new SyncStore(jdbc, new SearchRevision(jdbc), mock(SyncMetrics.class));
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).load().migrate();
            long id = jdbc.sql("INSERT INTO tracked_repositories (provider, full_name) VALUES ('github', :name) RETURNING id")
                    .param("name", REPOSITORY).query(Long.class).single();
            store.policy(id, new SyncStore.Policy(START, 30, BACKFILL_REQUESTS, 12, 1200, 240));
            store.enqueue(id, true);
            Instant started = Instant.now();
            var worker = new RepositorySync(store, github);
            assertTrue(step(transactions, worker));
            assertTrue(step(transactions, worker));
            String firstPage = jdbc.sql("SELECT next_url FROM sync_runs WHERE repository_id = :repository")
                    .param("repository", id).query(String.class).single();
            assertNotNull(firstPage);
            assertTrue(step(transactions, worker));
            long firstCount = store.status(id, false).orElseThrow().uniqueCommits();
            assertTrue(firstCount > 0);

            jdbc.sql("UPDATE sync_runs SET phase = 'COMMITS', next_url = :checkpoint WHERE repository_id = :repository")
                    .param("checkpoint", firstPage).param("repository", id).update();
            worker = new RepositorySync(store, github);
            assertTrue(step(transactions, worker));
            assertEquals(firstCount, store.status(id, false).orElseThrow().uniqueCommits());
            drain(transactions, worker, BACKFILL_REQUESTS);
            var historical = store.latest(id).orElseThrow();
            var stored = store.status(id, false).orElseThrow();
            int backfillRequests = requests.get();
            long backfillMillis = Duration.between(started, Instant.now()).toMillis();
            System.out.printf("PILOT backfill repository=%s start=%s end=%s status=%s commits=%d pulls=%d requests=%d "
                    + "elapsedMs=%d retries=%d failures=%d firstPageReplayBefore=%d firstPageReplayAfter=%d%n",
                    REPOSITORY, START, historical.windowEndUtc(), historical.status(), stored.uniqueCommits(),
                    stored.uniquePullRequests(), backfillRequests, backfillMillis, historical.retries(),
                    historical.failures(), firstCount, firstCount);
            assertEquals("SUCCEEDED", historical.status(), historical.error());
            assertEquals(backfillRequests, historical.requestsAttempted());
            assertEquals(stored.uniqueCommits(), historical.commitsInserted());
            assertEquals(stored.uniquePullRequests(), historical.pullsInserted());
            assertTrue(stored.uniquePullRequests() > 0);

            jdbc.sql("""
                    UPDATE tracked_repositories SET commits_synced_through = :end, pulls_synced_through = :end WHERE id = :id
                    """).param("end", historical.windowEndUtc()).param("id", id).update();
            store.policy(id, new SyncStore.Policy(START, 30, INCREMENTAL_REQUESTS, 7, 700, 180));
            store.enqueue(id, false);
            started = Instant.now();
            drain(transactions, worker, INCREMENTAL_REQUESTS);
            var incremental = store.latest(id).orElseThrow();
            var after = store.status(id, true).orElseThrow();
            System.out.printf("PILOT incremental status=%s phase=%s requests=%d elapsedMs=%d retries=%d failures=%d "
                    + "newCommits=%d newPulls=%d updatedPulls=%d%n",
                    incremental.status(), incremental.phase(), requests.get() - backfillRequests,
                    Duration.between(started, Instant.now()).toMillis(), incremental.retries(), incremental.failures(),
                    after.uniqueCommits() - stored.uniqueCommits(), after.uniquePullRequests() - stored.uniquePullRequests(),
                    incremental.pullsUpdated());
            assertEquals(requests.get() - backfillRequests, incremental.requestsAttempted());
            assertTrue("PAUSED".equals(incremental.status()) || "SUCCEEDED".equals(incremental.status()),
                    incremental.status() + " " + incremental.error());
            if ("PAUSED".equals(incremental.status())) {
                assertEquals(historical.windowEndUtc().toInstant(), jdbc.sql(
                        "SELECT pulls_synced_through FROM tracked_repositories WHERE id = :id")
                        .param("id", id).query(OffsetDateTime.class).single().toInstant());
            }
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private static boolean step(TransactionTemplate transactions, RepositorySync worker) {
        return Boolean.TRUE.equals(transactions.execute(status -> worker.processNext()));
    }

    private static void drain(TransactionTemplate transactions, RepositorySync worker, int budget) {
        for (int step = 0; step <= budget && step(transactions, worker); step++) {
            // Each call represents one independently committed worker step.
        }
    }
}
