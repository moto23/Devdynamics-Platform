package com.devdynamics.platform.analytics;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class DemoWorkspaceController {
    private final JdbcClient jdbc;
    private final boolean elasticsearchConfigured;

    DemoWorkspaceController(JdbcClient jdbc, @Value("${devdynamics.search.enabled:false}") boolean elasticsearchConfigured) {
        this.jdbc = jdbc;
        this.elasticsearchConfigured = elasticsearchConfigured;
    }

    @GetMapping("/api/demo/repositories")
    List<DemoRepository> repositories() {
        return jdbc.sql("""
                SELECT id, full_name, nickname, active, provider FROM tracked_repositories
                WHERE provider = 'demo' AND active ORDER BY id LIMIT 100
                """).query(DemoRepository.class).list();
    }

    @GetMapping("/api/demo/system")
    SystemStatus system() {
        String database = "UP";
        try {
            jdbc.sql("SELECT 1").query(Integer.class).single();
        } catch (DataAccessException failure) {
            database = "DOWN";
        }
        return new SystemStatus("UP", database, elasticsearchConfigured);
    }

    record DemoRepository(long id, String fullName, String nickname, boolean active, String provider) {}
    record SystemStatus(String api, String database, boolean elasticsearchConfigured) {}
}
