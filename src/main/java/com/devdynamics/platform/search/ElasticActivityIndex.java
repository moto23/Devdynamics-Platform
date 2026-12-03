package com.devdynamics.platform.search;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.ResponseException;
import org.elasticsearch.client.RestClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.search.SearchStore.Activity;
import com.devdynamics.platform.search.SearchStore.Document;
import com.devdynamics.platform.search.SearchStore.Filter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "devdynamics.search.enabled", havingValue = "true")
class ElasticActivityIndex {
    private static final Logger log = LoggerFactory.getLogger(ElasticActivityIndex.class);
    private static final int BATCH_SIZE = 400;
    private static final String MARKER = "__source_revision";
    private static final ContentType NDJSON = ContentType.create("application/x-ndjson", StandardCharsets.UTF_8);
    private static final String MAPPING = """
            {"settings":{"number_of_shards":1,"number_of_replicas":0},
             "mappings":{"dynamic":false,"properties":{
               "rowId":{"type":"long"},"repositoryId":{"type":"long"},"repository":{"type":"keyword"},
               "contributor":{"type":"keyword","normalizer":"lowercase"},"demo":{"type":"boolean"},
               "type":{"type":"keyword"},"reference":{"type":"text"},"title":{"type":"text"},
               "occurredAt":{"type":"date_nanos"}
             }}}
            """;
    private final RestClient client;
    private final ObjectMapper json;
    private final SearchStore postgres;
    private final SearchRevision revision;
    private final String alias;
    private final SearchTelemetry telemetry;
    private final ReentrantLock rebuildLock = new ReentrantLock();

    ElasticActivityIndex(RestClient client, ObjectMapper json, SearchStore postgres, SearchRevision revision, String alias) {
        this(client, json, postgres, revision, alias, null);
    }

    @Autowired
    ElasticActivityIndex(RestClient client, ObjectMapper json, SearchStore postgres, SearchRevision revision,
            @Value("${devdynamics.search.index}") String alias, SearchTelemetry telemetry) {
        if (!alias.matches("[a-z][a-z0-9-]{0,79}")) {
            throw new IllegalArgumentException("DEVDYNAMICS_SEARCH_INDEX must use lowercase letters, digits or hyphens.");
        }
        this.client = client;
        this.json = json;
        this.postgres = postgres;
        this.revision = revision;
        this.alias = alias;
        this.telemetry = telemetry;
    }

    Optional<List<Document>> search(Filter filter, int offset, int limit) throws IOException {
        var current = revision.current();
        var physical = matchingIndex(current);
        if (physical.isEmpty()) {
            return Optional.empty();
        }
        var body = json.createObjectNode().put("from", offset).put("size", limit).put("track_total_hits", false);
        body.putArray("sort").addObject().put("occurredAt", "desc");
        body.withArray("sort").addObject().put("type", "asc");
        body.withArray("sort").addObject().put("rowId", "desc");
        var bool = body.putObject("query").putObject("bool");
        var terms = bool.putArray("filter");
        terms.addObject().putObject("term").put("demo", filter.demo());
        if (filter.repository() != null) {
            terms.addObject().putObject("term").put("repository", filter.repository());
        }
        if (filter.contributor() != null) {
            terms.addObject().putObject("term").put("contributor", filter.contributor());
        }
        if (filter.type() != null) {
            terms.addObject().putObject("term").put("type", filter.type().name);
        }
        if (filter.startDate() != null || filter.endDate() != null) {
            var range = terms.addObject().putObject("range").putObject("occurredAt");
            if (filter.startDate() != null) range.put("gte", filter.startDate().toInstant().toString());
            if (filter.endDate() != null) range.put("lte", filter.endDate().toInstant().toString());
        }
        if (filter.keyword() != null) {
            var keyword = bool.putArray("must").addObject().putObject("multi_match")
                    .put("query", filter.keyword()).put("operator", "and").put("type", "cross_fields");
            keyword.putArray("fields").add("title").add("reference");
        }

        var request = new Request("POST", "/" + physical.get() + "/_search");
        request.addParameter("allow_partial_search_results", "false");
        request.setJsonEntity(json.writeValueAsString(body));
        JsonNode response = perform(request);
        if (response.path("timed_out").asBoolean() || !response.path("hits").path("hits").isArray()) {
            return Optional.empty();
        }
        var documents = new ArrayList<Document>();
        for (JsonNode hit : response.path("hits").path("hits")) {
            documents.add(json.treeToValue(hit.path("_source"), Document.class));
        }
        return current.equals(revision.current()) ? Optional.of(documents) : Optional.empty();
    }

    @Scheduled(fixedDelayString = "${devdynamics.search.refresh-ms:60000}")
    void refreshIfNeeded() {
        try {
            boolean current = matchingIndex(revision.current()).isPresent();
            if (telemetry != null) telemetry.observed(true, current);
            if (!current) {
                reindex();
            }
        } catch (ResponseStatusException concurrentChanges) {
            // The next scheduled check can retry a busy or stale rebuild.
        } catch (IOException unavailable) {
            if (telemetry != null) telemetry.observed(false, false);
            log.warn("Elasticsearch refresh unavailable. PostgreSQL search remains available.");
        }
    }

    ReindexResult reindex() throws IOException {
        if (!rebuildLock.tryLock()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An Elasticsearch reindex is in progress.");
        }
        String staged = alias + "-build-" + UUID.randomUUID();
        boolean created = false;
        boolean publishing = false;
        try {
            var source = revision.current();
            var aliases = existingAliases();
            send("PUT", "/" + staged, MAPPING);
            created = true;
            long count = 0;
            for (Activity type : Activity.values()) {
                long after = 0;
                List<Document> documents;
                do {
                    documents = postgres.batch(type, after, BATCH_SIZE);
                    if (!documents.isEmpty()) {
                        bulk(staged, documents);
                        count += documents.size();
                        after = documents.getLast().rowId();
                    }
                } while (documents.size() == BATCH_SIZE);
            }
            send("PUT", "/" + staged + "/_doc/" + MARKER, json.writeValueAsString(source));
            send("POST", "/" + staged + "/_refresh", null);
            if (!source.equals(revision.current())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Source data changed during reindex. Retry shortly.");
            }

            var body = json.createObjectNode();
            var actions = body.putArray("actions");
            for (String old : aliases) {
                actions.addObject().putObject("remove_index").put("index", old);
            }
            actions.addObject().putObject("add").put("index", staged).put("alias", alias);
            publishing = true;
            var result = send("POST", "/_aliases", json.writeValueAsString(body));
            if (!result.path("acknowledged").asBoolean() || result.path("errors").asBoolean()) {
                throw new IOException("Elasticsearch did not acknowledge the index swap.");
            }
            if (telemetry != null) telemetry.rebuilt();
            return new ReindexResult(count, source.revision());
        } finally {
            try {
                if (created && !publishing) {
                    send("DELETE", "/" + staged, null);
                }
            } catch (IOException cleanupFailed) {
                log.warn("Could not remove an unpublished activity index.");
            } finally {
                rebuildLock.unlock();
            }
        }
    }

    private Optional<String> matchingIndex(SearchRevision.State state) throws IOException {
        try {
            var marker = send("GET", "/" + alias + "/_doc/" + MARKER, null);
            var source = marker.path("_source");
            String index = marker.path("_index").asText();
            long indexedRevision = source.path("revision").asLong(-1);
            boolean sameSource = owned(index) && state.sourceId().equals(source.path("sourceId").asText());
            if (telemetry != null) {
                telemetry.revisionLag(sameSource && indexedRevision >= 0 && indexedRevision <= state.revision()
                        ? state.revision() - indexedRevision : null);
            }
            if (sameSource && state.revision() == indexedRevision) {
                return Optional.of(index);
            }
            return Optional.empty();
        } catch (ResponseException missing) {
            if (missing.getResponse().getStatusLine().getStatusCode() == 404) {
                if (telemetry != null) telemetry.revisionLag(null);
                return Optional.empty();
            }
            throw missing;
        }
    }

    private List<String> existingAliases() throws IOException {
        try {
            var indexes = new ArrayList<String>();
            send("GET", "/_alias/" + alias, null).fieldNames().forEachRemaining(indexes::add);
            if (!indexes.stream().allMatch(this::owned)) {
                throw new IOException("Search alias targets an unrelated index.");
            }
            return indexes;
        } catch (ResponseException missing) {
            if (missing.getResponse().getStatusLine().getStatusCode() == 404) {
                return List.of();
            }
            throw missing;
        }
    }

    private boolean owned(String index) {
        return index.matches(alias + "-build-[0-9a-f-]{36}");
    }

    private void bulk(String index, List<Document> documents) throws IOException {
        var body = new StringBuilder();
        for (Document document : documents) {
            var operation = json.createObjectNode();
            operation.putObject("index").put("_id", document.documentId());
            body.append(json.writeValueAsString(operation)).append('\n');
            body.append(json.writeValueAsString(document)).append('\n');
        }
        var request = new Request("POST", "/" + index + "/_bulk");
        request.setEntity(new StringEntity(body.toString(), NDJSON));
        if (perform(request).path("errors").asBoolean(true)) {
            throw new IOException("Elasticsearch rejected an activity batch.");
        }
    }

    private JsonNode send(String method, String path, String body) throws IOException {
        var request = new Request(method, path);
        if (body != null) {
            request.setJsonEntity(body);
        }
        return perform(request);
    }

    private JsonNode perform(Request request) throws IOException {
        var entity = client.performRequest(request).getEntity();
        if (entity != null) {
            try (var body = entity.getContent()) {
                var response = json.readTree(body);
                if (response != null && response.isObject()) {
                    return response;
                }
            }
        }
        throw new IOException("Elasticsearch returned an unexpected response.");
    }

    record ReindexResult(long documents, long revision) {}
}
