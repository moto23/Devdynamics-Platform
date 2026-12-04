package com.devdynamics.platform;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class WorkspacePage {
    static final String DASHBOARD = "/dashboard";
    static final String ROOT = "/";
    static final String REPOSITORIES = "/repositories";
    static final String REPOSITORY = "/repositories/{id:[0-9]+|[A-Za-z0-9._-]+~[A-Za-z0-9._-]+}";
    static final String COMMITS = "/commits";
    static final String PULLS = "/pulls";
    static final String CONTRIBUTORS = "/contributors";
    static final String SEARCH = "/search";
    static final String SYSTEM = "/system";

    @GetMapping({ROOT, DASHBOARD, REPOSITORIES, REPOSITORY, COMMITS, PULLS, CONTRIBUTORS, SEARCH, SYSTEM, "/operator"})
    String shell() {
        return "forward:/index.html";
    }
}
