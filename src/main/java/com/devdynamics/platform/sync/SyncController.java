package com.devdynamics.platform.sync;

import java.time.OffsetDateTime;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.devdynamics.platform.sync.SyncStore.RunView;
import com.devdynamics.platform.sync.SyncStore.Policy;
import com.devdynamics.platform.sync.SyncStore.StatusView;
import com.devdynamics.platform.operator.OperatorAudit;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

@RestController
@RequestMapping({"/api/v1/repositories/{repositoryId}/sync", "/operator/api/repositories/{repositoryId}/sync"})
class SyncController {
    private final RepositorySync sync;
    private final SyncStore store;
    private final OperatorAudit audit;
    private final boolean schedulingEnabled;

    SyncController(RepositorySync sync, SyncStore store, OperatorAudit audit,
                   @Value("${DEVDYNAMICS_SCHEDULE_ENABLED:false}") boolean schedulingEnabled,
                   @Value("${devdynamics.sync.enabled:true}") boolean workerEnabled) {
        this.sync = sync;
        this.store = store;
        this.audit = audit;
        this.schedulingEnabled = schedulingEnabled && workerEnabled;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    RunView queue(@PathVariable @Positive long repositoryId) {
        return sync.queue(repositoryId);
    }

    @GetMapping
    RunView latest(@PathVariable @Positive long repositoryId) {
        return sync.latest(repositoryId);
    }

    @GetMapping("/status")
    StatusView status(@PathVariable @Positive long repositoryId) {
        return store.status(repositoryId, schedulingEnabled).orElseThrow(() ->
                new org.springframework.web.server.ResponseStatusException(HttpStatus.NOT_FOUND, "Repository not found."));
    }

    @PostMapping("/backfill")
    @ResponseStatus(HttpStatus.ACCEPTED)
    RunView backfill(@PathVariable @Positive long repositoryId) {
        return sync.queue(repositoryId, true);
    }

    @PostMapping("/recent")
    @ResponseStatus(HttpStatus.ACCEPTED)
    RunView recent(@PathVariable @Positive long repositoryId) {
        return sync.queueRecent(repositoryId);
    }

    @PostMapping("/pause")
    RunView pause(@PathVariable @Positive long repositoryId) {
        return sync.pause(repositoryId, true);
    }

    @PostMapping("/resume")
    RunView resume(@PathVariable @Positive long repositoryId) {
        return sync.pause(repositoryId, false);
    }

    @GetMapping("/policy")
    Policy policy(@PathVariable @Positive long repositoryId) {
        return sync.policy(repositoryId, null);
    }

    @PutMapping("/policy")
    Policy policy(@PathVariable @Positive long repositoryId, @Valid @RequestBody PolicyRequest body) {
        return sync.policy(repositoryId, new Policy(body.startDate(), body.lookbackDays(), body.requestBudget(),
                body.pageBudget(), body.recordBudget(), body.executionSeconds()));
    }

    @PutMapping("/publication")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    void publish(@PathVariable @Positive long repositoryId, @Valid @RequestBody PublicationRequest body,
                 HttpServletRequest request) {
        sync.publish(repositoryId, body.approved());
        audit.publication(request.getRequestURI().startsWith(request.getContextPath() + "/operator/"),
                repositoryId, body.approved());
    }

    record PolicyRequest(OffsetDateTime startDate, @Min(1) @Max(3650) int lookbackDays,
                         @Min(3) @Max(100) int requestBudget, @Min(1) @Max(100) int pageBudget,
                         @Min(1) @Max(10000) int recordBudget, @Min(30) @Max(1800) int executionSeconds) {}

    record PublicationRequest(@NotNull Boolean approved) {}
}
