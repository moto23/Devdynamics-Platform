package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.devdynamics.platform.search.SearchRevision;

@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
class PostgresIngestionTest {
    @Test
    void transactionalPagesReplayWithoutDuplicatesAndVisibilityIsRevocable() throws Exception {
        String schema = "devdynamics_test_" + UUID.randomUUID().toString().replace("-", "");
        var dataSource = new DriverManagerDataSource(System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + schema,
                System.getenv("DEVDYNAMICS_TEST_DB_USER"), System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        var jdbc = JdbcClient.create(dataSource);
        var store = new SyncStore(jdbc, mock(SearchRevision.class), mock(SyncMetrics.class));
        var transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).load().migrate();
            long id = repository(jdbc, "github", "owner/public");
            repository(jdbc, "github", "owner/private");
            repository(jdbc, "demo", "fixture/demo");
            store.publication(id, true);
            store.verifyPublication(id, 1);
            assertEquals(1, publicRepositories(jdbc));
            var governor = new GitHubQuota(jdbc);
            jdbc.sql("INSERT INTO github_core_budget VALUES ('anonymous', 5, now() + interval '40 minutes')").update();
            assertThrows(GitHubQuota.Deferred.class, () -> governor.reserve(false, false));
            governor.reserve(false, true);
            governor.reserve(true, false);
            assertEquals(4, jdbc.sql("SELECT remaining FROM github_core_budget WHERE credential_scope = 'anonymous'")
                    .query(Integer.class).single());
            jdbc.sql("UPDATE tracked_repositories SET private_repository = true WHERE id = :id").param("id", id).update();
            assertEquals(0, publicRepositories(jdbc));
            jdbc.sql("UPDATE tracked_repositories SET private_repository = false WHERE id = :id").param("id", id).update();

            var commit = new GitHubClient.Commit("abc", "Example", "Example",
                    Instant.parse("2026-01-01T00:00:00Z"), null);
            var pull = new GitHubClient.PullRequest("10", 1, "Example", "open", null,
                    commit.committedAt(), commit.committedAt(), null, null, null);
            transaction.executeWithoutResult(status -> {
                store.saveCommits(id, List.of(commit), 1L);
                status.setRollbackOnly();
            });
            assertEquals(1, store.saveCommits(id, List.of(commit), 1L).commitsInserted());
            assertEquals(0, store.saveCommits(id, List.of(commit), 1L).commitsInserted());
            assertEquals(1, store.savePulls(id, List.of(pull), 1L).pullsInserted());
            assertEquals(0, store.savePulls(id, List.of(pull), 1L).pullsUpdated());
            var edited = new GitHubClient.PullRequest("10", 1, "Edited", "closed", null,
                    pull.createdAt(), pull.updatedAt().plusSeconds(120), null, pull.updatedAt().plusSeconds(120), null);
            assertEquals(1, store.savePulls(id, List.of(edited), 1L).pullsUpdated());
            assertEquals(0, store.savePulls(id, List.of(pull), 1L).pullsUpdated());
            var tied = new GitHubClient.PullRequest("10", 1, "Stale same-second response", "open", null,
                    pull.createdAt(), edited.updatedAt(), null, null, null);
            assertEquals(0, store.savePulls(id, List.of(tied), 1L).pullsUpdated());
            assertEquals("closed", jdbc.sql("SELECT state FROM pull_requests").query(String.class).single());
            assertEquals(1, jdbc.sql("SELECT count(*) FROM pull_requests").query(Integer.class).single());
            assertEquals(0, jdbc.sql("SELECT count(*) FROM commits WHERE author_email IS NOT NULL")
                    .query(Integer.class).single());

            assertEquals(1, store.enqueue(id, true));
            assertEquals(0, store.enqueue(id, true));
            var next = transaction.execute(status -> store.next().orElseThrow());
            assertTrue(next.plan().backfill());
            assertEquals(next.id(), store.latest(id).orElseThrow().id());
            assertTrue(store.hasCurrentPublicFetchVerification(next));
            jdbc.sql("UPDATE tracked_repositories SET public_verified_at = now() - interval '29 minutes 45 seconds' WHERE id = :id")
                    .param("id", id).update();
            assertFalse(store.hasCurrentPublicFetchVerification(next));
            store.verifyPublication(id, next.publicationEpoch());
            assertTrue(store.hasCurrentPublicFetchVerification(next));
            try (var otherWorker = Executors.newSingleThreadExecutor()) {
                transaction.executeWithoutResult(status -> {
                    var claimed = store.next().orElseThrow();
                    var contender = otherWorker.submit(() -> transaction.execute(tx -> store.next().isEmpty()));
                    try {
                        assertTrue(contender.get(5, TimeUnit.SECONDS));
                    } catch (Exception failure) {
                        throw new AssertionError("Concurrent queue claim failed", failure);
                    }
                    store.beginRequest(claimed);
                    store.progress(claimed, SyncStore.Phase.HEAD, null, Instant.now(), null, SyncStore.Counts.NONE);
                    status.setRollbackOnly();
                });
            }
            assertEquals("METADATA", store.latest(id).orElseThrow().phase());
            assertEquals(0L, store.latest(id).orElseThrow().requestsAttempted());
            store.changePause(id, true);
            assertTrue(Boolean.TRUE.equals(transaction.execute(status -> store.next().isEmpty())));
            store.changePause(id, false);
            assertEquals(next.id(), transaction.execute(status -> store.next().orElseThrow().id()).longValue());

            store.revokeObservedPublication(id);
            assertEquals(0, publicRepositories(jdbc));
            assertTrue(store.status(id, false).orElseThrow().nextEligibleSyncAt() == null);
            assertEquals(1, jdbc.sql("""
                    SELECT count(*) FROM operator_audit_events
                    WHERE action = 'PUBLICATION_REVOCATION' AND actor = 'SYSTEM' AND repository_id = :id
                    """).param("id", id).query(Integer.class).single());
            store.publication(id, true);
            store.verifyPublication(id, 3);
            assertEquals(0, jdbc.sql("""
                    SELECT count(*) FROM commits c JOIN public_github_repositories r
                      ON r.id = c.repository_id AND r.publication_epoch = c.publication_epoch
                    """).query(Integer.class).single());

            long scheduled = repository(jdbc, "github", "owner/scheduled");
            jdbc.sql("UPDATE tracked_repositories SET sync_interval_minutes = 5 WHERE id = :id")
                    .param("id", scheduled).update();
            assertTrue(store.status(scheduled, true).orElseThrow().nextEligibleSyncAt() != null);
            store.enqueueDue();
            store.enqueueDue();
            assertEquals(1, jdbc.sql("SELECT count(*) FROM sync_runs WHERE repository_id = :id")
                    .param("id", scheduled).query(Integer.class).single());
            assertEquals(1, jdbc.sql("""
                    SELECT count(*) FROM operator_audit_events
                    WHERE actor = 'SYSTEM' AND action = 'SYNC' AND repository_id = :id
                    """).param("id", scheduled).query(Integer.class).single());
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private static long repository(JdbcClient jdbc, String provider, String name) {
        return jdbc.sql("INSERT INTO tracked_repositories (provider, full_name, external_id, private_repository)"
                + " VALUES (:provider, :name, :name, :private) RETURNING id")
                .param("provider", provider).param("name", name).param("private", name.endsWith("/private"))
                .query(Long.class).single();
    }

    private static int publicRepositories(JdbcClient jdbc) {
        return jdbc.sql("SELECT count(*) FROM public_github_repositories").query(Integer.class).single();
    }
}
