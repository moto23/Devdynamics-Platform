package com.devdynamics.platform.sync;

import java.util.concurrent.TimeUnit;
import java.util.Map;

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
    private final Map<String, Counter> transitions;
    private final Counter duplicates;
    private final Counter inserted;
    private final Counter updated;

    SyncMetrics(MeterRegistry registry) {
        commits = registry.counter("devdynamics.sync.records", "type", "commit");
        pullRequests = registry.counter("devdynamics.sync.records", "type", "pull_request");
        success = runMeters(registry, "success");
        failure = runMeters(registry, "failure");
        transitions = java.util.stream.Stream.of("paused", "resumed", "retrying", "rate_limited", "provisional", "partial")
                .collect(java.util.stream.Collectors.toUnmodifiableMap(java.util.function.Function.identity(),
                        outcome -> registry.counter("devdynamics.sync.transitions", "outcome", outcome)));
        duplicates = registry.counter("devdynamics.sync.duplicates");
        inserted = registry.counter("devdynamics.sync.inserted");
        updated = registry.counter("devdynamics.sync.updated");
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

    void dispositions(SyncStore.Counts counts) {
        int added = counts.commitsInserted() + counts.pullsInserted();
        int changed = counts.commitsUpdated() + counts.pullsUpdated();
        afterCommit(() -> {
            inserted.increment(added);
            updated.increment(changed);
            duplicates.increment(counts.commits() + counts.pulls() - added - changed);
        });
    }

    void transition(String outcome) {
        afterCommit(transitions.get(outcome)::increment);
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
