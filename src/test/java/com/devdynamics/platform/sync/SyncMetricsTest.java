package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class SyncMetricsTest {
    @Test
    void measuresOnlyCommittedRecordsAndTerminalOutcomes() {
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new SyncMetrics(registry);
            var commitCount = registry.counter("devdynamics.sync.records", "type", "commit");
            var pullCount = registry.counter("devdynamics.sync.records", "type", "pull_request");
            var successes = registry.counter("devdynamics.sync.runs", "outcome", "success");
            var failures = registry.counter("devdynamics.sync.runs", "outcome", "failure");
            var failureDuration = registry.timer("devdynamics.sync.duration", "outcome", "failure");

            TransactionSynchronizationManager.initSynchronization();
            try {
                metrics.pageCommitted(3, 2);
                metrics.runCompleted(true, 100);
                assertEquals(0, commitCount.count());
                assertEquals(0, successes.count());
                TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }

            TransactionSynchronizationManager.initSynchronization();
            try {
                metrics.pageCommitted(2, 1);
                metrics.runCompleted(false, 200);
                TransactionSynchronizationManager.getSynchronizations().forEach(
                        synchronization -> synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
            }

            assertEquals(3, commitCount.count());
            assertEquals(2, pullCount.count());
            assertEquals(1, successes.count());
            assertEquals(0, failures.count());
            metrics.runCompleted(false, 400);
            assertEquals(1, failures.count());
            assertEquals(400, failureDuration.totalTime(TimeUnit.MILLISECONDS));
        } finally {
            registry.close();
        }
    }
}
