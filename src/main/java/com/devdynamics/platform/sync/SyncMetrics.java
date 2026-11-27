package com.devdynamics.platform.sync;

import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

@Component
class SyncMetrics {
    private final Counter commits;
    private final Counter pullRequests;
    private final RunMeters success;
    private final RunMeters failure;

    SyncMetrics(MeterRegistry registry) {
        commits = registry.counter("devdynamics.sync.records", "type", "commit");
        pullRequests = registry.counter("devdynamics.sync.records", "type", "pull_request");
        success = runMeters(registry, "success");
        failure = runMeters(registry, "failure");
    }

    void pageCommitted(int commitCount, int pullCount) {
        if (commitCount != 0 || pullCount != 0) {
            afterCommit(() -> {
                commits.increment(commitCount);
                pullRequests.increment(pullCount);
            });
        }
    }

    void runCompleted(boolean succeeded, long durationMs) {
        RunMeters meters = succeeded ? success : failure;
        afterCommit(() -> {
            meters.count().increment();
            meters.duration().record(durationMs, TimeUnit.MILLISECONDS);
        });
    }

    private static RunMeters runMeters(MeterRegistry registry, String outcome) {
        return new RunMeters(registry.counter("devdynamics.sync.runs", "outcome", outcome),
                registry.timer("devdynamics.sync.duration", "outcome", outcome));
    }

    private static void afterCommit(Runnable update) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    update.run();
                }
            });
        } else {
            update.run();
        }
    }

    private record RunMeters(Counter count, Timer duration) {}
}
