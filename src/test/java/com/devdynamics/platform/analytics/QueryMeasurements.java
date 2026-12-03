package com.devdynamics.platform.analytics;

import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

public final class QueryMeasurements {
    public static final int WARMUP = 10;
    public static final int SAMPLES = 100;
    private static final ObjectMapper JSON = new ObjectMapper();

    private QueryMeasurements() {}

    public static Map<String, Object> measure(Statement statement, Map<String, String> queries, String version) throws Exception {
        var result = new LinkedHashMap<String, Object>();
        result.put("schemaVersion", version);
        try (var sizes = statement.executeQuery("""
                SELECT pg_database_size(current_database()),
                       pg_indexes_size('commits') + pg_indexes_size('pull_requests') + pg_indexes_size('contributors'),
                       pg_table_size('commits') + pg_table_size('pull_requests') + pg_table_size('contributors')
                """)) {
            sizes.next();
            result.put("databaseBytes", sizes.getLong(1));
            result.put("indexBytes", sizes.getLong(2));
            result.put("tableBytes", sizes.getLong(3));
        }
        var summaries = new LinkedHashMap<String, Object>();
        for (var query : queries.entrySet()) {
            var times = new ArrayList<Double>();
            JsonNode plan = null;
            boolean write = query.getKey().equals("write-200");
            for (int i = 0; i < WARMUP + SAMPLES; i++) {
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
