package com.devdynamics.platform.search;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.search.SearchStore.Activity;
import com.devdynamics.platform.search.SearchStore.Document;
import com.devdynamics.platform.search.SearchStore.Filter;

@ExtendWith(MockitoExtension.class)
class ActivitySearchTest {
    private static final Document DOC = new Document(12, 9, "owner/repo", "Alice", false, "commit", "a123",
            "Add search", OffsetDateTime.parse("2026-01-05T00:00:00Z"));

    @Mock private SearchStore postgres;
    @Mock private ElasticActivityIndex elastic;
    @Mock private ObjectProvider<ElasticActivityIndex> index;

    @Test
    void servesPostgresWithFiltersAndNextPageWhenElasticIsUnavailable() throws IOException {
        var filter = new Filter("search", "owner/repo", "alice", Activity.COMMIT, false);
        when(index.getIfAvailable()).thenReturn(elastic);
        when(elastic.search(filter, 1, 2)).thenThrow(new IOException("test outage"));
        when(postgres.search(filter, 1, 2)).thenReturn(List.of(DOC, DOC));

        var result = new ActivitySearch(postgres, index).search(" search ", "Owner/Repo", "ALICE", "commit", false, 1, 1);
        assertEquals("postgresql", result.engine());
        assertEquals(1, result.page());
        assertEquals(List.of(DOC), result.items());
        assertTrue(result.hasNext());
    }

    @Test
    void usesElasticOnlyWhenItReturnsAReadyResult() throws IOException {
        var filter = new Filter(null, null, null, null, true);
        when(index.getIfAvailable()).thenReturn(elastic);
        when(elastic.search(filter, 0, 26)).thenReturn(Optional.of(List.of(DOC)));
        assertEquals("elasticsearch", new ActivitySearch(postgres, index).search(null, null, null, "", true, 0, 25).engine());
        verifyNoInteractions(postgres);
    }

    @Test
    void disabledEngineUsesPostgresAndRejectsReindexAndUnboundedPages() {
        var search = new ActivitySearch(postgres, index);
        when(postgres.search(new Filter(null, null, null, null, false), 0, 26)).thenReturn(List.of());
        assertEquals("postgresql", search.search(null, null, null, "", false, 0, 25).engine());
        assertThrows(ResponseStatusException.class, search::reindex);
        assertThrows(ResponseStatusException.class, () -> search.search(null, null, null, "", false, 100, 100));
    }
}
