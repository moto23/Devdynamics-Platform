package com.devdynamics.platform.analytics;

import javax.sql.DataSource;

import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.devdynamics.platform.search.SearchRevision;

@RestController
class DemoController {
    private final DataSource dataSource;
    private final SearchRevision search;

    DemoController(DataSource dataSource, SearchRevision search) {
        this.dataSource = dataSource;
        this.search = search;
    }

    @PostMapping("/api/v1/demo")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void initialize() {
        new ResourceDatabasePopulator(new ClassPathResource("db/demo/backend_mvp.sql")).execute(dataSource);
        search.changed();
    }
}
