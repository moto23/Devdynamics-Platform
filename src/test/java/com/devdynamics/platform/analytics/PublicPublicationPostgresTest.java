package com.devdynamics.platform.analytics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
class PublicPublicationPostgresTest {
    @Test
    void allPublicProjectionsRequireCurrentVerificationAndRowProvenance() throws Exception {
        String schema = "devdynamics_public_" + UUID.randomUUID().toString().replace("-", "");
        var dataSource = new DriverManagerDataSource(System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + schema,
                System.getenv("DEVDYNAMICS_TEST_DB_USER"), System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        var jdbc = JdbcClient.create(dataSource);
        var controller = new PublicGitHubController(new AnalyticsQueries(jdbc), jdbc);
        try {
            Flyway.configure().dataSource(dataSource).schemas(schema).load().migrate();
            long allowed = repository(jdbc, "owner/visible", "github", false, 0);
            long privateRepo = repository(jdbc, "owner/private", "github", true, 0);
            long stale = repository(jdbc, "owner/stale", "github", false, 31);
            long demo = repository(jdbc, "demo/fixture", "demo", false, 0);
            for (long id : new long[] { allowed, privateRepo, stale, demo }) {
                jdbc.sql("""
                        INSERT INTO sync_runs (repository_id, triggered_by, status, phase, completed_at, publication_epoch)
                        VALUES (:id, 'fixture', 'SUCCEEDED', 'DONE', now(), 2)
                        """).param("id", id).update();
            }
            String visibleSha = "abc111" + "0".repeat(34);
            commit(jdbc, allowed, visibleSha, 2);
            commit(jdbc, allowed, "abc222" + "0".repeat(34), 1);
            commit(jdbc, privateRepo, "abc333" + "0".repeat(34), 2);
            commit(jdbc, stale, "abc444" + "0".repeat(34), 2);
            commit(jdbc, demo, "abc555" + "0".repeat(34), 2);
            jdbc.sql("""
                    INSERT INTO pull_requests (repository_id, external_id, number, title, state,
                        created_at, updated_at, merged_at, publication_epoch)
                    VALUES (:id, '100', 7, 'Fixture title', 'closed',
                        now() - interval '1 hour', now() - interval '30 minutes', now() - interval '30 minutes', 2)
                    """).param("id", allowed).update();
            Instant end = Instant.now().plusSeconds(5);
            assertEquals(1, controller.summary(null, null, end).totalCommits());
            assertEquals(1, controller.summary(null, null, end).totalPullRequests());
            assertEquals(1, controller.commits(null, null, end).getFirst().commits());
            assertEquals(1, controller.pulls(null, null, end).getFirst().mergedCount());
            assertEquals("owner/visible", controller.repositories(0, 25).getFirst().fullName());
            assertEquals(1, controller.repositories(0, 25).size());
            assertEquals(visibleSha, controller.search("abc", "owner/visible", 0, 25).getFirst().reference());
            assertEquals("https://github.com/owner/visible/pull/7",
                    controller.search("7", "owner/visible", 0, 25).getFirst().url());
            assertTrue(controller.search("abc", "owner/private", 0, 25).isEmpty());

            var json = JsonMapper.builder().findAndAddModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).build();
            var exporter = new PublicSnapshot(jdbc, json);
            var transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
            transaction.setReadOnly(true);
            transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
            byte[] encoded = transaction.execute(status -> exporter.export());
            var snapshot = json.readTree(encoded);
            assertEquals(1, snapshot.path("repositories").size());
            assertEquals("owner/visible", snapshot.at("/repositories/0/fullName").asText());
            assertEquals(1, snapshot.at("/repositories/0/totals/commits").asLong());
            assertEquals(1, snapshot.at("/repositories/0/totals/mergedPullRequests").asLong());
            assertEquals(0.5, snapshot.at("/repositories/0/totals/medianCycleHours").asDouble());
            assertEquals(1, snapshot.at("/repositories/0/days/0/commits").asLong());
            assertTrue(!snapshot.toString().contains("Fixture title") && !snapshot.toString().contains("Fixture name"));
            assertTrue(Instant.parse(snapshot.path("expiresAt").asText()).isBefore(Instant.now().plusSeconds(1801)));

            var intelligence = new EngineeringIntelligenceController(new EngineeringIntelligence(jdbc));
            var filter = new EngineeringIntelligenceController.ActivityFilter(null, null, null, null, false);
            long contributor = jdbc.sql("""
                    INSERT INTO contributors (provider, external_id, login) VALUES ('github', '22', 'fixture-dev')
                    RETURNING id
                    """).query(Long.class).single();
            jdbc.sql("UPDATE commits SET contributor_id = :contributor WHERE repository_id = :id")
                    .param("contributor", contributor).param("id", allowed).update();
            var edges = intelligence.constellation(filter, 100);
            assertEquals(1, edges.size());
            assertEquals("fixture-dev", edges.getFirst().contributor());
            assertEquals(1, edges.getFirst().commits());
            assertEquals(1, intelligence.pulls(filter, 100).getFirst().merged());
            assertEquals(1, intelligence.atlas(filter).days().stream().mapToLong(EngineeringIntelligence.Day::commits).sum());
            assertEquals(1, intelligence.coverage(null, 100).size());
            var history = intelligence.commits(filter, 0);
            assertEquals(1, history.items().size());
            assertEquals(visibleSha, history.items().getFirst().sha());
            assertEquals("fixture-dev", history.items().getFirst().contributor());
            assertTrue(intelligence.commits(filter, 1).items().isEmpty());
            var pr = intelligence.pullHistory(filter, 0).items().getFirst();
            assertEquals(7, pr.number());
            assertEquals("merged", pr.state());
            assertTrue(!json.writeValueAsString(history).contains("Fixture message"));
            assertTrue(!json.writeValueAsString(pr).contains("Fixture title"));
            assertEquals(1, intelligence.contributorRankings(filter, 25).getFirst().commits());

            jdbc.sql("UPDATE tracked_repositories SET publication_approved = false WHERE id = :id")
                    .param("id", allowed).update();
            var atlas = intelligence.atlas(filter);
            assertTrue(atlas.repositories().isEmpty());
            assertTrue(atlas.days().stream().allMatch(day -> day.commits() + day.pullRequestsOpened() + day.pullRequestsMerged() == 0));
            assertTrue(intelligence.constellation(filter, 100).isEmpty());
            assertTrue(intelligence.pulls(filter, 100).isEmpty());
            assertTrue(intelligence.coverage("owner/visible", 100).isEmpty());
            assertTrue(intelligence.commits(filter, 0).items().isEmpty());
            assertTrue(intelligence.pullHistory(filter, 0).items().isEmpty());
            assertTrue(intelligence.contributorRankings(filter, 25).isEmpty());
            assertEquals(0, controller.summary(null, null, end).totalCommits());
            assertTrue(controller.search("7", "owner/visible", 0, 25).isEmpty());
            assertTrue(controller.repositories(0, 25).isEmpty());
            byte[] withdrawn = transaction.execute(status -> exporter.export());
            assertEquals(0, json.readTree(withdrawn).path("repositories").size());
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private static long repository(JdbcClient jdbc, String name, String provider, boolean privateRepo, int ageMinutes) {
        return jdbc.sql("""
                INSERT INTO tracked_repositories (full_name, external_id, provider, private_repository,
                    publication_approved, publication_epoch, public_verified_at)
                VALUES (:name, :name, :provider, :private, true, 2, now() - :minutes * interval '1 minute')
                RETURNING id
                """).param("name", name).param("provider", provider).param("private", privateRepo)
                .param("minutes", ageMinutes).query(Long.class).single();
    }

    private static void commit(JdbcClient jdbc, long id, String sha, long epoch) {
        jdbc.sql("""
                INSERT INTO commits (repository_id, sha, author_name, message, committed_at, publication_epoch)
                VALUES (:id, :sha, 'Fixture name', 'Fixture message', now() - interval '1 minute', :epoch)
                """).param("id", id).param("sha", sha).param("epoch", epoch).update();
    }
}
