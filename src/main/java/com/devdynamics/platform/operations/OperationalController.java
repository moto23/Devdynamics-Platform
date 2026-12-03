package com.devdynamics.platform.operations;

import java.time.Instant;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.search.SearchTelemetry;

@RestController
class OperationalController {
    private final OperationalState operations;
    private final SearchTelemetry search;

    OperationalController(OperationalState operations, SearchTelemetry search) {
        this.operations = operations;
        this.search = search;
    }

    @GetMapping("/api/public/operations")
    OperationalState.PublicHealth publicHealth() {
        return operations.publicSummary();
    }

    @GetMapping({"/operator/api/operations", "/api/v1/operations"})
    Health operatorHealth() {
        var state = operations.sample();
        if (state == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Operational state is unavailable.");
        return new Health(operations.scheduling(), operations.publicationExpected(), state, search.status());
    }

    @PutMapping("/api/v1/operations/publication")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void publication(@RequestBody PublicationNotice notice) {
        operations.observe(notice.outcome(), notice.expiresAt());
    }

    record Health(boolean schedulingEnabled, boolean publicationExpected, OperationalState.State ingestionAndPublication,
                  SearchTelemetry.Status search) {}
    record PublicationNotice(OperationalState.Outcome outcome, Instant expiresAt) {}
}
