package com.devdynamics.platform.sync;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "devdynamics.sync.enabled", matchIfMissing = true)
class SyncScheduler {
    private final RepositorySync sync;
    private final SyncStore store;
    private final boolean schedulingEnabled;

    SyncScheduler(RepositorySync sync, SyncStore store,
                  @Value("${DEVDYNAMICS_SCHEDULE_ENABLED:false}") boolean schedulingEnabled) {
        this.sync = sync;
        this.store = store;
        this.schedulingEnabled = schedulingEnabled;
    }

    @Scheduled(fixedDelayString = "${DEVDYNAMICS_SYNC_POLL_MS:2000}")
    void processQueue() {
        for (int page = 0; page < 4 && sync.processNext(); page++) {
            // Each call independently commits one page and its checkpoint.
        }
    }

    @Scheduled(fixedDelay = 60_000)
    void scheduleDueRepositories() {
        if (schedulingEnabled) store.enqueueDue();
    }

    @Scheduled(fixedDelay = 60_000)
    void refreshPublicVisibility() {
        // Reverify up to the production cohort in separate transactions when the service wakes.
        for (int checked = 0; checked < 6; checked++) {
            if (!sync.refreshPublication()) break;
        }
    }
}
