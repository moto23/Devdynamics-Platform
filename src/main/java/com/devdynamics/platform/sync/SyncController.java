package com.devdynamics.platform.sync;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.devdynamics.platform.sync.SyncStore.RunView;

import jakarta.validation.constraints.Positive;

@RestController
@RequestMapping("/api/v1/repositories/{repositoryId}/sync")
class SyncController {
    private final RepositorySync sync;

    SyncController(RepositorySync sync) {
        this.sync = sync;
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
}
