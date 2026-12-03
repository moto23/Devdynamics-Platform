package com.devdynamics.platform.analytics;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import com.fasterxml.jackson.databind.ObjectMapper;

@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_QUERY_BENCHMARK", matches = "true")
@EnabledIfEnvironmentVariable(named = "DEVDYNAMICS_TEST_JDBC_URL",
        matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost)(?::[0-9]+)?/[a-zA-Z0-9_]+")
class PostgresQueryBenchmarkTest {
    private static final int WARMUP = 10;
    private static final int SAMPLES = 100;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMIT_WINDOW = "a.committed_at BETWEEN '2026-01-15' AND '2026-01-22'";
    private static final String PR_WINDOW = "a.merged_at BETWEEN '2026-01-15' AND '2026-01-22'";
    private static final String ALLOWED = " JOIN public_github_repositories p ON p.id = a.repository_id"
            + " AND p.publication_epoch = a.publication_epoch WHERE ";
    private static final String GLOBAL = """
            SELECT a.id, a.message, a.committed_at, c.login, r.full_name
            FROM commits a JOIN tracked_repositories r ON r.id = a.repository_id
            LEFT JOIN contributors c ON c.id = a.contributor_id
            WHERE r.active AND r.provider = 'github'
            """;
    private static final String WRITE = """
            INSERT INTO commits (repository_id, contributor_id, sha, author_name, message, committed_at, publication_epoch)
            SELECT 1 + i % 6, 1 + i % 300, md5('write' || i), 'Fixture', 'scheduler reconcile', now(), 1
            FROM generate_series(1, 200) i
            """;

    @Test
    void measuresMatchedWorkloads() throws Exception {
        String schema = "benchmark_" + UUID.randomUUID().toString().replace("-", "");
        var config = Flyway.configure().schemas(schema);
        var source = new DriverManagerDataSource(System.getenv("DEVDYNAMICS_TEST_JDBC_URL") + "?currentSchema=" + schema,
                System.getenv("DEVDYNAMICS_TEST_DB_USER"), System.getenv("DEVDYNAMICS_TEST_DB_PASSWORD"));
        config.dataSource(source);
        config.target("6").load().migrate();
        var jdbc = JdbcClient.create(source);
        try {
            new ResourceDatabasePopulator(new ClassPathResource("phase3b-dataset.sql")).execute(source);
            assertEquals(36000L, jdbc.sql("SELECT (SELECT count(*) FROM commits) + (SELECT count(*) FROM pull_requests)")
                    .query(Long.class).single());
            var report = new LinkedHashMap<String, Object>();
            report.put("dataset", "phase3b-fixture-v1: 24000 commits, 12000 PRs, six repositories, 300 contributors");
            report.put("warmup", WARMUP);
            report.put("samplesPerQuery", SAMPLES);
            report.put("concurrency", 1);
            try (var connection = source.getConnection(); var statement = connection.createStatement()) {
                statement.execute("SET TIME ZONE 'UTC'");
                report.put("before", measure(statement, "V6"));
                var migrated = Flyway.configure().dataSource(source).schemas(schema).load().migrate();
                if (migrated.migrationsExecuted > 0) {
                    report.put("after", measure(statement, migrated.targetSchemaVersion));
                }
            }
            Files.write(Path.of("target/postgres-query-benchmark.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(report));
        } finally {
            jdbc.sql("DROP SCHEMA " + schema + " CASCADE").update();
        }
    }

    private static Map<String, Object> measure(java.sql.Statement statement, String version) throws Exception {
        statement.execute("VACUUM (FULL, ANALYZE) commits");
        statement.execute("VACUUM (FULL, ANALYZE) pull_requests");
        var queries = new LinkedHashMap<String, String>();
        queries.put("overview", "SELECT (SELECT count(*) FROM commits a" + ALLOWED + COMMIT_WINDOW
                + "), (SELECT count(*) FROM pull_requests a" + ALLOWED + "a.created_at BETWEEN '2026-01-15' AND '2026-01-22')");
        queries.put("daily", "SELECT (a.committed_at AT TIME ZONE 'UTC')::date, count(*) FROM commits a"
                + ALLOWED + COMMIT_WINDOW + " GROUP BY 1 ORDER BY 1");
        queries.put("ranking", "SELECT a.contributor_id, count(*) FROM commits a" + ALLOWED + COMMIT_WINDOW
                + " GROUP BY 1 ORDER BY 2 DESC, 1 LIMIT 25");
        queries.put("pr-cycle", "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM a.merged_at - a.created_at))"
                + " FROM pull_requests a" + ALLOWED + PR_WINDOW + " AND a.merged_at >= a.created_at AND p.id = 2");
        queries.put("repository-date", GLOBAL + " AND r.full_name = 'benchmark/repo-2' AND " + COMMIT_WINDOW
                + " ORDER BY a.committed_at DESC, a.id DESC LIMIT 25");
        queries.put("normalized-login", GLOBAL + " AND lower(c.login) = 'bench-133' AND " + COMMIT_WINDOW
                + " ORDER BY a.committed_at DESC, a.id DESC LIMIT 25");
        queries.put("global-head", GLOBAL + " ORDER BY a.committed_at DESC, a.id DESC LIMIT 25");
        queries.put("global-deep", GLOBAL + " AND (a.committed_at, a.id) < ('2026-01-10', 7776)"
                + " ORDER BY a.committed_at DESC, a.id DESC LIMIT 25");
        queries.put("global-pulls", """
                SELECT a.id, a.title, a.updated_at, r.full_name FROM pull_requests a
                JOIN tracked_repositories r ON r.id = a.repository_id WHERE r.active AND r.provider = 'github'
                ORDER BY a.updated_at DESC, a.id DESC LIMIT 25
                """);
        queries.put("fts", GLOBAL + " AND to_tsvector('simple', a.message || ' ' || a.sha)"
                + " @@ plainto_tsquery('simple', 'scheduler reconcile') ORDER BY a.committed_at DESC, a.id DESC LIMIT 25");
        queries.put("eligibility", "SELECT full_name FROM public_github_repositories ORDER BY full_name LIMIT 25");
        queries.put("write-200", WRITE);
        var result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", version);
        try (var rs = statement.executeQuery("""
                SELECT pg_database_size(current_database()),
                       pg_indexes_size('commits') + pg_indexes_size('pull_requests') + pg_indexes_size('contributors'),
                       pg_table_size('commits') + pg_table_size('pull_requests') + pg_table_size('contributors')
                """)) {
            rs.next();
            result.put("databaseBytes", rs.getLong(1));
            result.put("indexBytes", rs.getLong(2));
            result.put("tableBytes", rs.getLong(3));
        }
        var summaries = new LinkedHashMap<String, Object>();
        for (var query : queries.entrySet()) {
            var times = new ArrayList<Double>();
            com.fasterxml.jackson.databind.JsonNode plan = null;
            boolean write = query.getKey().equals("write-200");
            for (int i = 0; i < WARMUP + SAMPLES; i++) {
                // Roll back each batch. A fresh physical rewrite precedes the next schema measurement.
                if (write) statement.execute("BEGIN");
                try (var rows = statement.executeQuery("EXPLAIN (ANALYZE, BUFFERS, TIMING OFF, FORMAT JSON) " + query.getValue())) {
                    rows.next();
                    plan = JSON.readTree(rows.getString(1)).get(0);
                    if (i >= WARMUP) times.add(plan.required("Execution Time").doubleValue());
                } finally {
                    if (write) statement.execute("ROLLBACK");
                }
            }
            Collections.sort(times);
            var timing = Map.of("p50Ms", times.get(49), "p95Ms", times.get(94), "p99Ms", times.get(98), "errors", 0);
            System.out.println("QUERY_BENCH " + version + " " + query.getKey() + " " + JSON.writeValueAsString(timing));
            summaries.put(query.getKey(), Map.of("timing", timing, "plan", plan));
        }
        result.put("queries", summaries);
        System.out.println("QUERY_STORAGE " + version + " " + JSON.writeValueAsString(
                Map.of("databaseBytes", result.get("databaseBytes"), "indexBytes", result.get("indexBytes"), "tableBytes", result.get("tableBytes"))));
        return result;
    }
}
