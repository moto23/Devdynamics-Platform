package com.devdynamics.platform.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.util.EntityUtils;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.search.SearchRevision.State;
import com.devdynamics.platform.search.SearchStore.Activity;
import com.devdynamics.platform.search.SearchStore.Document;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

class ElasticActivityIndexTest {
    private static final String OLD = "activity-build-11111111-1111-1111-1111-111111111111";
    private static final State SOURCE = new State("db-id", 7);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final RestClient client = mock(RestClient.class);
    private final SearchStore store = mock(SearchStore.class);
    private final SearchRevision revision = mock(SearchRevision.class);
    private final List<Request> requests = new ArrayList<>();

    @Test
    void rebuildsWithStableIdsBeforeSwappingTheAlias() throws Exception {
        prepareMockCluster();
        when(revision.current()).thenReturn(SOURCE);
        when(store.batch(Activity.COMMIT, 0, 400)).thenReturn(List.of(document("commit", "abc")));
        when(store.batch(Activity.PULL_REQUEST, 0, 400)).thenReturn(List.of(document("pull-request", "12")));

        assertEquals(new ElasticActivityIndex.ReindexResult(2, 7), index().reindex());
        var bulk = requests.stream().filter(request -> request.getEndpoint().endsWith("/_bulk")).toList();
        assertEquals(2, bulk.size());
        assertEquals("commit-3-abc", bulkId(bulk.getFirst()));
        assertEquals("pull-request-3-12", bulkId(bulk.getLast()));
        var publish = requests.getLast();
        assertEquals("/_aliases", publish.getEndpoint());
        var actions = json.readTree(EntityUtils.toString(publish.getEntity())).path("actions");
        assertEquals(OLD, actions.get(0).path("remove_index").path("index").asText());
        assertEquals("activity", actions.get(1).path("add").path("alias").asText());
    }

    @Test
    void neverPublishesAnIndexBuiltAgainstAnOlderRevision() throws Exception {
        prepareMockCluster();
        when(revision.current()).thenReturn(SOURCE, new State("db-id", 8));
        when(store.batch(Activity.COMMIT, 0, 400)).thenReturn(List.of());
        when(store.batch(Activity.PULL_REQUEST, 0, 400)).thenReturn(List.of());
        assertThrows(ResponseStatusException.class, () -> index().reindex());
        assertTrue(requests.stream().noneMatch(request -> request.getEndpoint().equals("/_aliases")));
        assertEquals("DELETE", requests.getLast().getMethod());
    }

    private void prepareMockCluster() throws Exception {
        when(client.performRequest(any(Request.class))).thenAnswer(call -> {
            Request request = call.getArgument(0);
            requests.add(request);
            String response = switch (request.getEndpoint()) {
                case "/_alias/activity" -> "{\"" + OLD + "\":{}}";
                case "/_aliases" -> "{\"acknowledged\":true}";
                default -> "{\"errors\":false}";
            };
            var result = mock(Response.class);
            when(result.getEntity()).thenReturn(new StringEntity(response, ContentType.APPLICATION_JSON));
            return result;
        });
    }

    private ElasticActivityIndex index() {
        return new ElasticActivityIndex(client, json, store, revision, "activity");
    }

    private static Document document(String type, String reference) {
        return new Document(9, 3, "owner/repo", "alice", false, type, reference, "Title",
                OffsetDateTime.parse("2026-01-01T00:00:00Z"));
    }

    private String bulkId(Request request) throws Exception {
        String metadata = EntityUtils.toString(request.getEntity()).lines().findFirst().orElseThrow();
        return json.readTree(metadata).path("index").path("_id").asText();
    }
}
