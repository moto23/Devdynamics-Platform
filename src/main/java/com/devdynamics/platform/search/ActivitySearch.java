package com.devdynamics.platform.search;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.search.SearchStore.Activity;
import com.devdynamics.platform.search.SearchStore.Document;
import com.devdynamics.platform.search.SearchStore.Filter;

@Service
class ActivitySearch {
    private static final int MAX_WINDOW = 10_000;
    private final SearchStore postgres;
    private final ObjectProvider<ElasticActivityIndex> index;
    private final SearchTelemetry telemetry;

    ActivitySearch(SearchStore postgres, ObjectProvider<ElasticActivityIndex> index) {
        this(postgres, index, null);
    }

    @Autowired
    ActivitySearch(SearchStore postgres, ObjectProvider<ElasticActivityIndex> index, SearchTelemetry telemetry) {
        this.postgres = postgres;
        this.index = index;
        this.telemetry = telemetry;
    }

    SearchPage search(String q, String repository, String contributor, String type, boolean demo, int page, int size) {
        return search(q, repository, contributor, type, demo, page, size, null, null);
    }

    SearchPage search(String q, String repository, String contributor, String type, boolean demo, int page, int size,
                      OffsetDateTime startDate, OffsetDateTime endDate) {
        if (startDate != null && endDate != null && startDate.isAfter(endDate)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "startDate must be at or before endDate.");
        }
        long offset = (long) page * size;
        if (offset >= MAX_WINDOW) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Search is limited to the first 10,000 matches.");
        }
        Activity activity = switch (type) {
            case "" -> null;
            case "commit" -> Activity.COMMIT;
            case "pull-request" -> Activity.PULL_REQUEST;
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use type commit or pull-request.");
        };
        var filter = new Filter(blankToNull(q), lower(repository), lower(contributor), activity, demo, startDate, endDate);
        int limit = Math.min(size + 1, MAX_WINDOW - (int) offset);
        var elastic = index.getIfAvailable();
        if (elastic != null) {
            try {
                var results = elastic.search(filter, (int) offset, limit);
                if (results.isPresent()) {
                    if (telemetry != null) telemetry.observed(true, true);
                    return page(results.get(), page, size, "elasticsearch");
                }
                if (telemetry != null) telemetry.fallback(false);
            } catch (IOException unavailable) {
                if (telemetry != null) telemetry.fallback(true);
                // The relational data is available even when search infrastructure is down.
            }
        }
        return page(postgres.search(filter, (int) offset, limit), page, size, "postgresql");
    }

    ElasticActivityIndex.ReindexResult reindex() {
        var elastic = index.getIfAvailable();
        if (elastic == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Elasticsearch indexing is disabled.");
        }
        try {
            return elastic.reindex();
        } catch (IOException unavailable) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Elasticsearch reindex did not complete.");
        }
    }

    private static SearchPage page(List<Document> results, int page, int size, String engine) {
        return new SearchPage(results.subList(0, Math.min(size, results.size())), page, size, results.size() > size, engine);
    }

    private static String lower(String value) {
        String normalized = blankToNull(value);
        return normalized == null ? null : normalized.toLowerCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    record SearchPage(List<Document> items, int page, int size, boolean hasNext, String engine) {}
}
