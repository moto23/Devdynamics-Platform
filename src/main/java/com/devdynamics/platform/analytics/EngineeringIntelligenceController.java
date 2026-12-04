package com.devdynamics.platform.analytics;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.analytics.AnalyticsQueries.Filters;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/api/public/analytics")
class EngineeringIntelligenceController {
    private final EngineeringIntelligence intelligence;

    EngineeringIntelligenceController(EngineeringIntelligence intelligence) {
        this.intelligence = intelligence;
    }

    @GetMapping("/atlas")
    EngineeringIntelligence.Atlas atlas(@Valid @ModelAttribute ActivityFilter query) {
        var range = range(query);
        return intelligence.atlas(range.filters(), range.from(), range.through());
    }

    @GetMapping("/constellation")
    List<EngineeringIntelligence.Relationship> constellation(@Valid @ModelAttribute ActivityFilter query,
            @RequestParam(defaultValue = "40") @Min(1) @Max(100) int limit) {
        return intelligence.relationships(range(query).filters(), limit);
    }

    @GetMapping("/pr-intelligence")
    List<EngineeringIntelligence.PullCohort> pulls(@Valid @ModelAttribute ActivityFilter query,
            @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
        return intelligence.pulls(range(query).filters(), limit);
    }

    @GetMapping("/coverage")
    List<EngineeringIntelligence.Coverage> coverage(@RequestParam(required = false) @Size(max = 140) String repository,
            @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
        return intelligence.coverage(repository, limit);
    }

    @GetMapping("/commit-history")
    EngineeringIntelligence.History<EngineeringIntelligence.CommitEntry> commits(@Valid @ModelAttribute ActivityFilter query,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset) {
        return intelligence.commits(range(query).filters(), offset);
    }

    @GetMapping("/pr-history")
    EngineeringIntelligence.History<EngineeringIntelligence.PullEntry> pullHistory(@Valid @ModelAttribute ActivityFilter query,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset) {
        return intelligence.pullHistory(range(query).filters(), offset);
    }

    @GetMapping("/contributor-rankings")
    List<EngineeringIntelligence.Ranking> contributorRankings(@Valid @ModelAttribute ActivityFilter query,
            @RequestParam(defaultValue = "25") @Min(1) @Max(100) int limit) {
        return intelligence.rankings(range(query).filters(), limit);
    }

    private static Range range(ActivityFilter query) {
        LocalDate through = query.through() == null ? LocalDate.now(ZoneOffset.UTC) : query.through();
        LocalDate from = query.from() == null ? through.minusDays(29) : query.from();
        if (from.getYear() < 1970 || through.getYear() > 9999 || from.isAfter(through)
                || ChronoUnit.DAYS.between(from, through) >= 366) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Use a UTC date range of at most 366 days.");
        }
        return new Range(from, through, new Filters(from.atStartOfDay().toInstant(ZoneOffset.UTC),
                through.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).minus(1, ChronoUnit.MICROS),
                query.repository(), query.contributor(), query.excludeBots(), false));
    }

    record ActivityFilter(@DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate through, @Size(max = 140) String repository,
                          @Size(max = 100) String contributor, Boolean excludeBots) {}
    private record Range(LocalDate from, LocalDate through, Filters filters) {}
}
