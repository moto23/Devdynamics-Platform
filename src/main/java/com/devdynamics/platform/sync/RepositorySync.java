package com.devdynamics.platform.sync;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.sync.SyncStore.Counts;
import com.devdynamics.platform.sync.SyncStore.Job;
import com.devdynamics.platform.sync.SyncStore.Phase;
import com.devdynamics.platform.sync.SyncStore.RunView;

@Service
class RepositorySync {
    private final SyncStore store;
    private final GitHubClient github;

    RepositorySync(SyncStore store, GitHubClient github) {
        this.store = store;
        this.github = github;
    }

    @Transactional
    RunView queue(long repositoryId) {
        var repository = store.target(repositoryId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository not found."));
        if (!repository.active() || !"github".equals(repository.provider())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Only active GitHub repositories can be synchronized.");
        }
        store.enqueue(repositoryId);
        return latest(repositoryId);
    }

    RunView latest(long repositoryId) {
        return store.latest(repositoryId).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "No synchronization run found."));
    }

    @Transactional
    boolean processNext() {
        var job = store.next();
        if (job.isEmpty()) {
            return false;
        }
        process(job.get());
        return true;
    }

    private void process(Job job) {
        if (!job.active()) {
            store.pause(job, "CANCELLED", "Repository is inactive.", null, false);
            return;
        }

        try {
            switch (job.phase()) {
                case METADATA -> {
                    Instant window = Instant.now().truncatedTo(ChronoUnit.SECONDS);
                    var response = github.metadata(job.fullName());
                    store.metadata(job.repositoryId(), response.value());
                    store.progress(job, Phase.HEAD, null, window, response.rateLimitedUntil(), Counts.NONE);
                }
                case HEAD -> {
                    var response = github.head(job.fullName());
                    if (response.value() == null) {
                        startPulls(job, response.rateLimitedUntil(), Counts.NONE);
                    } else {
                        URI first = github.commitsUrl(job.fullName(), response.value(),
                                since(job.commitsSyncedThrough(), job.windowEnd()), job.windowEnd());
                        store.progress(job, Phase.COMMITS, first, job.windowEnd(), response.rateLimitedUntil(), Counts.NONE);
                    }
                }
                case COMMITS -> {
                    var page = github.commits(URI.create(job.nextUrl()));
                    Counts counts = store.saveCommits(job.repositoryId(), page.items());
                    if (page.next() == null) {
                        startPulls(job, page.rateLimitedUntil(), counts);
                    } else {
                        store.progress(job, Phase.COMMITS, page.next(), job.windowEnd(), page.rateLimitedUntil(), counts);
                    }
                }
                case PULLS -> {
                    var page = github.pulls(URI.create(job.nextUrl()),
                            since(job.pullsSyncedThrough(), job.windowEnd()), job.windowEnd());
                    Counts counts = store.savePulls(job.repositoryId(), page.items());
                    if (page.next() == null) {
                        store.completeFeed(job);
                    }
                    store.progress(job, page.next() == null ? Phase.DONE : Phase.PULLS,
                            page.next(), job.windowEnd(), page.rateLimitedUntil(), counts);
                }
                case DONE -> throw new IllegalStateException("Completed sync run was selected.");
            }
        } catch (GitHubClient.Failure failure) {
            if (failure.retryAt != null) {
                store.pause(job, "RATE_LIMITED", failure.getMessage(), failure.retryAt, true);
            } else if (failure.transientFailure && job.attempts() < 4) {
                store.pause(job, "RETRYING", failure.getMessage(), Instant.now().plusSeconds(15L << job.attempts()), false);
            } else {
                store.pause(job, "FAILED", failure.getMessage(), null, false);
            }
        } catch (DateTimeException | IllegalArgumentException malformed) {
            store.pause(job, "FAILED", "GitHub returned an invalid record or page.", null, false);
        }
    }

    private void startPulls(Job job, Instant rateLimit, Counts counts) {
        store.completeFeed(job);
        store.progress(job, Phase.PULLS, github.pullsUrl(job.fullName()), job.windowEnd(), rateLimit, counts);
    }

    private static Instant since(Instant watermark, Instant windowEnd) {
        return watermark == null ? windowEnd.minus(30, ChronoUnit.DAYS) : watermark.minus(10, ChronoUnit.MINUTES);
    }
}
