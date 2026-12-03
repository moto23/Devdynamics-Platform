package com.devdynamics.platform.search;

import java.time.OffsetDateTime;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

@RestController
class SearchController {
    private final ActivitySearch search;

    SearchController(ActivitySearch search) {
        this.search = search;
    }

    @GetMapping({"/api/v1/search", "/api/demo/search"})
    ActivitySearch.SearchPage search(HttpServletRequest request, @RequestParam(required = false) @Size(max = 200) String q,
            @RequestParam(required = false) @Size(max = 140) String repository,
            @RequestParam(required = false) @Size(max = 100) String contributor,
            @RequestParam(defaultValue = "") String type, @RequestParam(defaultValue = "false") boolean demo,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "25") @Min(1) @Max(100) int size,
            @RequestParam(required = false) OffsetDateTime startDate,
            @RequestParam(required = false) OffsetDateTime endDate) {
        boolean publicDemo = !"/api/v1/search".equals(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        return startDate == null && endDate == null
                ? search.search(q, repository, contributor, type, publicDemo || demo, page, size)
                : search.search(q, repository, contributor, type, publicDemo || demo, page, size, startDate, endDate);
    }

    @PostMapping("/api/v1/search/reindex")
    ElasticActivityIndex.ReindexResult reindex() {
        return search.reindex();
    }
}
