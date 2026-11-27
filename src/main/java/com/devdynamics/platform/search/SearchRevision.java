package com.devdynamics.platform.search;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class SearchRevision {
    private final JdbcClient jdbc;

    public SearchRevision(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public void changed() {
        jdbc.sql("UPDATE activity_search_state SET revision = revision + 1 WHERE id = 1").update();
    }

    State current() {
        return jdbc.sql("SELECT source_id::text AS source_id, revision FROM activity_search_state WHERE id = 1")
                .query(State.class).single();
    }

    record State(String sourceId, long revision) {}
}
