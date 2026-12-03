package com.devdynamics.platform.search;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class SearchStore {
    private final JdbcClient jdbc;

    SearchStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Document> search(Filter filter, int offset, int limit) {
        var params = new HashMap<String, Object>();
        params.put("demo", filter.demo());
        params.put("offset", offset);
        params.put("limit", limit);
        String scope = " AND (r.provider = 'demo') = :demo";
        if (filter.repository() != null) {
            scope += " AND r.full_name = :repository";
            params.put("repository", filter.repository());
        }
        if (filter.contributor() != null) {
            scope += " AND lower(c.login) = :contributor";
            params.put("contributor", filter.contributor());
        }
        if (filter.startDate() != null) params.put("startDate", filter.startDate());
        if (filter.endDate() != null) params.put("endDate", filter.endDate());
        if (filter.keyword() != null) {
            params.put("keyword", filter.keyword());
        }
        String commits = filtered(Activity.COMMIT, scope, filter);
        String pulls = filtered(Activity.PULL_REQUEST, scope, filter);
        String source = filter.type() == Activity.COMMIT ? commits : filter.type() == Activity.PULL_REQUEST
                ? pulls : commits + " UNION ALL " + pulls;
        return query(source + " ORDER BY occurred_at DESC, type ASC, row_id DESC LIMIT :limit OFFSET :offset", params);
    }

    List<Document> batch(Activity type, long after, int size) {
        return query(type.select() + " AND a.id > :after ORDER BY a.id LIMIT :size", Map.of("after", after, "size", size));
    }

    private static String filtered(Activity type, String scope, Filter filter) {
        String dates = (filter.startDate() == null ? "" : " AND " + type.timestamp + " >= :startDate")
                + (filter.endDate() == null ? "" : " AND " + type.timestamp + " <= :endDate");
        return type.select() + scope + dates + (filter.keyword() == null ? "" : " AND to_tsvector('simple', "
                + type.keywords + ") @@ plainto_tsquery('simple', :keyword)");
    }

    private List<Document> query(String sql, Map<String, Object> params) {
        return jdbc.sql(sql).params(params).query(Document.class).list();
    }

    enum Activity {
        COMMIT("commit", "commits", "a.sha", "a.message", "a.committed_at", "a.message || ' ' || a.sha"),
        PULL_REQUEST("pull-request", "pull_requests", "a.number::text", "a.title", "a.updated_at",
                "a.title || ' ' || a.number::text");

        final String name;
        private final String table;
        private final String reference;
        private final String title;
        private final String timestamp;
        private final String keywords;

        Activity(String name, String table, String reference, String title, String timestamp, String keywords) {
            this.name = name;
            this.table = table;
            this.reference = reference;
            this.title = title;
            this.timestamp = timestamp;
            this.keywords = keywords;
        }

        String select() {
            return """
                    SELECT a.id AS row_id, r.id AS repository_id, r.full_name AS repository, c.login AS contributor,
                           (r.provider = 'demo') AS demo, '%s' AS type, %s AS reference, %s AS title, %s AS occurred_at
                    FROM %s a JOIN tracked_repositories r ON r.id = a.repository_id
                    LEFT JOIN contributors c ON c.id = a.contributor_id
                    WHERE r.active AND r.provider IN ('github', 'demo')
                    """.formatted(name, reference, title, timestamp, table);
        }
    }

    record Filter(String keyword, String repository, String contributor, Activity type, boolean demo,
                  OffsetDateTime startDate, OffsetDateTime endDate) {
        Filter(String keyword, String repository, String contributor, Activity type, boolean demo) {
            this(keyword, repository, contributor, type, demo, null, null);
        }
    }

    record Document(long rowId, long repositoryId, String repository, String contributor, boolean demo, String type,
                    String reference, String title, OffsetDateTime occurredAt) {
        String documentId() {
            return type + "-" + repositoryId + "-" + reference;
        }
    }
}
