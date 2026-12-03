package com.devdynamics.platform.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.apache.http.HttpHost;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.devdynamics.platform.search.SearchStore.Activity;
import com.devdynamics.platform.search.SearchStore.Filter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"devdynamics.admin-key=test-only-key", "devdynamics.sync.enabled=false",
                "devdynamics.search.enabled=false", "server.address=127.0.0.1", "server.compression.enabled=false"})
@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_SEARCH_INTEGRATION", matches = "true")
class ElasticsearchPostgresIntegrationTest {
    private static final String SCHEMA = "search_" + UUID.randomUUID().toString().replace("-", "");
    private static final String ALIAS = "activity-" + UUID.randomUUID();
    private static final String WINDOW = "?from=2026-01-15&through=2026-01-22";
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @LocalServerPort int port;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> System.getenv("DEVDYNAMICS_TEST_DB_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        registry.add("spring.flyway.schemas", () -> SCHEMA);
    }

    @AfterAll
    static void dropSchema(@Autowired JdbcClient jdbc) {
        jdbc.sql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE").update();
    }

    @Test
    void verifiesRealIndexAndPublicAuthority(@Autowired DataSource source) throws Exception {
        new ResourceDatabasePopulator(new ClassPathResource("phase3b-dataset.sql")).execute(source);
        // Deterministic fixtures never leave this disposable test database or its disposable search index.
        jdbc.sql("""
                UPDATE commits SET author_email = 'fixture@example.invalid', message = 'fixture secret text'
                WHERE id = 24
                """).update();
        jdbc.sql("""
                INSERT INTO tracked_repositories (id, full_name, external_id, provider) VALUES (7, 'demo/fixture', '7', 'demo')
                """).update();
        jdbc.sql("""
                INSERT INTO commits (repository_id, sha, author_name, message, committed_at)
                VALUES (7, 'deadbeef', 'Test only', 'fixture demo text', '2026-01-20T09:00Z')
                """).update();
        var report = new LinkedHashMap<String, Object>();
        report.put("http", verifyPublicEndpoints());
        var postgres = new SearchStore(jdbc);
        var revision = new SearchRevision(jdbc);
        try (var real = RestClient.builder(new HttpHost("127.0.0.1", 9200)).build();
             var disconnected = RestClient.builder(new HttpHost("127.0.0.1", 1)).build()) {
            var index = new ElasticActivityIndex(real, json, postgres, revision, ALIAS);
            var built = index.reindex();
            assertEquals(36001, built.documents());
            var old = alias(real);
            assertEquals(36002, request(real, "GET", "/" + ALIAS + "/_count").path("count").asLong());
            var filters = List.of(new Filter(null, null, null, null, false),
                    new Filter("scheduler reconcile", null, null, null, false),
                    new Filter(null, "benchmark/repo-2", "bench-133", Activity.COMMIT, false),
                    new Filter(null, "benchmark/repo-2", null, Activity.PULL_REQUEST, false,
                            OffsetDateTime.parse("2026-01-15T00:00Z"), OffsetDateTime.parse("2026-01-22T00:00Z")),
                    new Filter("fixture demo", null, null, Activity.COMMIT, true));
            for (Filter filter : filters) {
                var first = index.search(filter, 0, 25).orElseThrow();
                var next = index.search(filter, 25, 25).orElseThrow();
                assertFalse(first.isEmpty());
                assertEquals(postgres.search(filter, 0, 25), first);
                assertEquals(postgres.search(filter, 25, 25), next);
                assertTrue(Collections.disjoint(first, next));
            }
            ActivitySearch search = new ActivitySearch(postgres, provider(index));
            assertEquals("elasticsearch", search.search("scheduler", null, null, "", false, 0, 25).engine());

            var interrupted = mock(RestClient.class);
            var bulks = new AtomicInteger();
            when(interrupted.performRequest(any(Request.class))).thenAnswer(call -> {
                Request request = call.getArgument(0);
                if (request.getEndpoint().endsWith("/_bulk") && bulks.incrementAndGet() == 2) {
                    throw new IOException("Simulated interrupted transfer after a real first batch");
                }
                return real.performRequest(request);
            });
            assertThrows(IOException.class, () -> new ElasticActivityIndex(interrupted, json, postgres, revision, ALIAS).reindex());
            assertEquals(old, alias(real));
            assertEquals(1, request(real, "GET", "/_cat/indices/" + ALIAS + "-build-*?format=json").size());

            // The physical index intentionally stays stale through these authoritative PostgreSQL changes.
            String sha = jdbc.sql("SELECT sha FROM commits WHERE id = 24").query(String.class).single();
            assertEquals(1, publicSearch("benchmark/repo-1", sha).size());
            jdbc.sql("UPDATE tracked_repositories SET publication_approved = false WHERE id = 1").update();
            jdbc.sql("UPDATE tracked_repositories SET public_verified_at = now() - interval '31 minutes' WHERE id = 2").update();
            jdbc.sql("UPDATE tracked_repositories SET private_repository = true WHERE id = 3").update();
            jdbc.sql("UPDATE tracked_repositories SET active = false WHERE id = 4").update();
            jdbc.sql("DELETE FROM tracked_repositories WHERE id = 5").update();
            for (int id = 1; id <= 5; id++) {
                assertTrue(publicSearch("benchmark/repo-" + id, "a").isEmpty());
            }
            assertTrue(publicSearch("demo/fixture", "deadbeef").isEmpty());
            assertFalse(publicSearch("benchmark/repo-6", "a").isEmpty());
            assertEquals(1, get("/api/public/analytics/coverage").size());
            assertEquals(0, get("/api/public/snapshot").path("repositories").size(),
                    "The fixture has no successful sync and must not appear in a snapshot");
            revision.changed();
            assertEquals("postgresql", search.search("scheduler", null, null, "", false, 0, 25).engine());
            var recovered = index.reindex();
            assertNotEquals(old, alias(real));
            assertEquals(1, request(real, "GET", "/_cat/indices/" + ALIAS + "-build-*?format=json").size());
            assertEquals(recovered.documents() + 1, request(real, "GET", "/" + ALIAS + "/_count").path("count").asLong());
            assertEquals("elasticsearch", search.search("scheduler", null, null, "", false, 0, 25).engine());
            var unavailable = new ElasticActivityIndex(disconnected, json, postgres, revision, ALIAS);
            assertEquals("postgresql", new ActivitySearch(postgres, provider(unavailable))
                    .search("scheduler", null, null, "", false, 0, 25).engine());
            report.put("search", Map.of("initialActivityDocuments", built.documents(),
                    "recoveredActivityDocuments", recovered.documents(), "parityCases", filters.size(),
                    "comparedPagesPerCase", 2, "aliasSwap", true, "interruptedBulkRecovery", true,
                    "staleFallback", true, "unavailableFallback", true, "publicationIsolation", true));
        }
        Files.write(Path.of("target/search-http-integration.json"), json.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
        System.out.println("SEARCH_HTTP " + json.writeValueAsString(report));
    }

    private Map<String, Object> verifyPublicEndpoints() throws Exception {
        String atlas = "/api/public/analytics/atlas" + WINDOW;
        assertEquals(8, get(atlas).path("days").size());
        assertEquals("GitHub", get(atlas).path("source").asText());
        var day = get("/api/public/analytics/atlas?from=2026-01-20&through=2026-01-20&repository=benchmark/repo-2")
                .path("days").get(0);
        assertTrue(day.path("commits").asLong() > 0);
        String constellation = "/api/public/analytics/constellation" + WINDOW + "&excludeBots=true&limit=10";
        var edges = get(constellation);
        assertEquals(10, edges.size());
        assertEquals(edges, get(constellation));
        assertFalse(edges.get(0).path("bot").asBoolean());
        assertTrue(edges.get(0).path("edgeId").asText().startsWith("github:edge:"));
        String cohort = "/api/public/analytics/pr-intelligence" + WINDOW;
        var pulls = get(cohort);
        assertEquals(6, pulls.size());
        assertTrue(pulls.get(0).path("open").asLong() > 0);
        assertEquals(24, pulls.get(0).path("medianMergeHours").asDouble());
        assertEquals(24, pulls.get(0).path("p95MergeHours").asDouble());
        assertEquals(pulls.get(0).path("merged").asLong(), pulls.get(0).path("mergedOneToThreeDays").asLong());
        assertEquals(400, send("/api/public/analytics/atlas?from=2020-01-01&through=2026-01-01").statusCode());
        assertEquals(401, send("/api/v1/search").statusCode());
        var result = new LinkedHashMap<String, Object>();
        result.put("warmup", 10);
        result.put("samplesPerEndpoint", 100);
        result.put("concurrency", 1);
        for (String path : List.of(atlas, constellation, cohort)) {
            var milliseconds = new ArrayList<Double>();
            for (int i = 0; i < 110; i++) {
                long start = System.nanoTime();
                var response = send(path);
                long duration = System.nanoTime() - start;
                assertEquals(200, response.statusCode(), path);
                if (i >= 10) milliseconds.add(duration / 1_000_000.0);
            }
            Collections.sort(milliseconds);
            result.put(path, Map.of("p50Ms", milliseconds.get(49), "p95Ms", milliseconds.get(94),
                    "p99Ms", milliseconds.get(98), "errors", 0));
        }
        return result;
    }

    private JsonNode publicSearch(String repository, String q) throws Exception {
        var result = get("/api/public/search?repository=" + repository + "&q=" + q);
        assertFalse(result.toString().contains("fixture secret text"));
        assertFalse(result.toString().contains("example.invalid"));
        return result;
    }

    private JsonNode get(String path) throws Exception {
        var response = send(path);
        assertEquals(200, response.statusCode(), path + " " + response.body());
        return json.readTree(response.body());
    }

    private HttpResponse<String> send(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String alias(RestClient client) throws Exception {
        return request(client, "GET", "/_alias/" + ALIAS).fieldNames().next();
    }

    private JsonNode request(RestClient client, String method, String path) throws Exception {
        var parts = path.split("\\?", 2);
        var request = new Request(method, parts[0]);
        if (parts.length == 2) request.addParameter("format", "json");
        try (var contents = client.performRequest(request).getEntity().getContent()) {
            return json.readTree(contents);
        }
    }

    private static ObjectProvider<ElasticActivityIndex> provider(ElasticActivityIndex index) {
        return new StaticListableBeanFactory(Map.of("activityIndex", index)).getBeanProvider(ElasticActivityIndex.class);
    }
}
