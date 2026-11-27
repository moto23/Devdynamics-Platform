package com.devdynamics.platform.analytics;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.HandlerMapping;

import com.devdynamics.platform.analytics.AnalyticsQueries.CommitTrend;
import com.devdynamics.platform.analytics.AnalyticsQueries.Connection;
import com.devdynamics.platform.analytics.AnalyticsQueries.ContributorStats;
import com.devdynamics.platform.analytics.AnalyticsQueries.Filters;
import com.devdynamics.platform.analytics.AnalyticsQueries.PrCycle;
import com.devdynamics.platform.analytics.AnalyticsQueries.Summary;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping({"/api/v1/analytics", "/api/demo/analytics"})
class AnalyticsController {
    private final AnalyticsQueries analytics;

    AnalyticsController(AnalyticsQueries analytics) {
        this.analytics = analytics;
    }

    @GetMapping("/summary")
    Summary summary(@ModelAttribute Filters filters, HttpServletRequest request) {
        return analytics.summary(demoScope(filters, request));
    }

    @GetMapping("/commit-trends")
    List<CommitTrend> commitTrends(@ModelAttribute Filters filters, HttpServletRequest request) {
        return analytics.commitTrends(demoScope(filters, request));
    }

    @GetMapping("/pr-cycle-time")
    List<PrCycle> prCycle(@ModelAttribute Filters filters, HttpServletRequest request) {
        return analytics.prCycle(demoScope(filters, request));
    }

    @GetMapping("/contributors")
    Connection<ContributorStats> contributors(@ModelAttribute Filters filters, HttpServletRequest request,
                                               @RequestParam(required = false) @Size(max = 150) String search,
                                               @RequestParam(defaultValue = "commits") String sortBy,
                                               @RequestParam(defaultValue = "true") boolean descending,
                                               @RequestParam(required = false) @Size(max = 150) String after,
                                               @RequestParam(defaultValue = "25") @Min(1) @Max(100) int first) {
        return analytics.contributors(demoScope(filters, request), search, sortBy, descending, after, first);
    }

    @GetMapping("/activity")
    Connection<?> activity(@ModelAttribute Filters filters, HttpServletRequest request, @RequestParam(defaultValue = "commits") String type,
                           @RequestParam(required = false) String state,
                           @RequestParam(required = false) @Size(max = 150) String after,
                           @RequestParam(defaultValue = "25") @Min(1) @Max(100) int first) {
        return analytics.activity(demoScope(filters, request), type, state, after, first);
    }

    private Filters demoScope(Filters filters, HttpServletRequest request) {
        Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!(route instanceof String pattern) || !pattern.startsWith("/api/v1/analytics/")) {
            return new Filters(filters.startDate(), filters.endDate(), filters.repository(), filters.contributor(),
                    filters.excludeBots(), true);
        }
        return filters;
    }
}
