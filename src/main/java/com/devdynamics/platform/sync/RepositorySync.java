package com.devdynamics.platform.sync;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.sync.SyncStore.Counts;
import com.devdynamics.platform.sync.SyncStore.Job;
import com.devdynamics.platform.sync.SyncStore.Phase;
import com.devdynamics.platform.sync.SyncStore.Policy;
import com.devdynamics.platform.sync.SyncStore.RunView;

@Service
class RepositorySync {
    private static final Instant EARLIEST_GITHUB_DATE = Instant.parse("1970-01-01T00:00:00Z");
    private final SyncStore store;
    private final GitHubClient github;
    private final UUID worker = UUID.randomUUID();

    RepositorySync(SyncStore store, GitHubClient github) {
        this.store = store;
        this.github = github;
    }

    @Transactional
    RunView queue(long repositoryId) {
        return queue(repositoryId, false);
    }

    @Transactional
    RunView queue(long repositoryId, boolean backfill) {
        requireGitHub(repositoryId, true);
        if (store.enqueue(repositoryId, backfill) == 0 && backfill) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A synchronization run already exists.");
        }
        return latest(repositoryId);
    }

    @Transactional
    RunView queueRecent(long repositoryId) {
        requireGitHub(repositoryId, true);
        if (store.enqueue(repositoryId, false, "recent") == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A synchronization run already exists.");
        }
        return latest(repositoryId);
    }

    @Transactional
    Policy policy(long repositoryId, Policy replacement) {
        requireGitHub(repositoryId, false);
        if (replacement != null) {
            if (replacement.startDate() != null && (replacement.startDate().toInstant().isBefore(EARLIEST_GITHUB_DATE)
                    || !replacement.startDate().toInstant().isBefore(Instant.now()))) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "History start must be between 1970 and now.");
            }
            store.policy(repositoryId, replacement);
        }
        return store.policy(repositoryId);
    }

    @Transactional
    void publish(long repositoryId, boolean approved) {
        if (!requireGitHub(repositoryId, approved).verifiedPublic() && approved) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Verify a public GitHub repository before approving it.");
        }
        store.publication(repositoryId, approved);
    }

    @Transactional
    RunView pause(long repositoryId, boolean paused) {
        requireGitHub(repositoryId, !paused);
        var run = latest(repositoryId);
        if (run.completedAtUtc() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "There is no unfinished synchronization run.");
        }
        store.changePause(repositoryId, paused);
        return latest(repositoryId);
    }

    private SyncStore.Target requireGitHub(long id, boolean mustBeActive) {
        var repository = store.target(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository not found."));
        if (!"github".equals(repository.provider()) || (mustBeActive && !repository.active())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An eligible GitHub repository is required.");
        }
        return repository;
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

    @Transactional
    void refreshPublication() {
        store.duePublicationCheck().ifPresent(check -> {
            try {
                var response = github.visibility(check.fullName());
                acceptMetadata(check.id(), check.externalId(), check.publicationEpoch(), response.value());
                if (response.rateLimitedUntil() != null) {
                    store.publicationRetry(check.id(), response.rateLimitedUntil(), true, false);
                }
            } catch (GitHubQuota.Deferred deferred) {
                store.publicationRetry(check.id(), deferred.retryAt, false, false);
            } catch (GitHubClient.Failure failure) {
                if (failure.accessLost) {
                    store.revokeObservedPublication(check.id());
                } else {
                    boolean limited = failure.retryAt != null;
                    store.publicationRetry(check.id(), limited ? failure.retryAt : Instant.now().plusSeconds(120),
                            limited && !failure.scopeLimited, true);
                }
            }
        });
    }

    private void process(Job job) {
        if (!job.active()) {
            store.pause(job, "CANCELLED", "Repository is inactive.", null, false);
            return;
        }
        boolean publicOnly = job.publicationEpoch() != null;
        if (publicOnly && !job.publicationCurrent()) {
            store.pause(job, "CANCELLED", "Publication approval changed.", null, false);
            return;
        }
        boolean bounded = job.plan() != null;
        boolean verifiedPublicFetch = publicOnly && job.phase() != Phase.METADATA
                && github.authenticatedPublicFetchEnabled();
        if (verifiedPublicFetch && !store.hasCurrentPublicFetchVerification(job)) {
            store.waitForPublicFetchVerification(job);
            return;
        }
        if (bounded) {
            if (budgetReached(job, Instant.now())) {
                if (job.recent()) store.finishRecent(job, true, Counts.NONE, null);
                else store.budgetPause(job);
                return;
            }
            store.beginRequest(job);
        }

        try {
            switch (job.phase()) {
                case METADATA -> {
                    Instant window = Instant.now().truncatedTo(ChronoUnit.SECONDS);
                    var response = bounded ? github.metadata(job.fullName(), publicOnly) : github.metadata(job.fullName());
                    acceptMetadata(job.repositoryId(), job.externalId(), job.publicationEpoch(), response.value());
                    if (job.recent()) {
                        Instant floor = window.minus(7, ChronoUnit.DAYS);
                        Instant start = since(job, job.pullsSyncedThrough(), window);
                        store.freezeWindows(job, null, start.isBefore(floor) ? floor : start);
                        store.progress(job, Phase.RECENT_PULLS, github.recentPullsUrl(response.value().externalId(),
                                job.plan().pageSize()), window, response.rateLimitedUntil(), Counts.NONE);
                    } else {
                        if (bounded) {
                            store.freezeWindows(job, since(job, job.commitsSyncedThrough(), window),
                                    since(job, job.pullsSyncedThrough(), window));
                        }
                        store.progress(job, Phase.HEAD, null, window, response.rateLimitedUntil(), Counts.NONE);
                    }
                }
                case HEAD -> {
                    var response = bounded ? github.head(resource(job), publicOnly) : github.head(job.fullName());
                    if (response.value() == null) {
                        startPulls(job, response.rateLimitedUntil(), Counts.NONE);
                    } else {
                        Instant start = job.commitsWindowStart() != null ? job.commitsWindowStart()
                                : since(job, job.commitsSyncedThrough(), job.windowEnd());
                        URI first = bounded ? github.commitsUrl(resource(job), response.value(),
                                start, job.windowEnd(), job.plan().pageSize())
                                : github.commitsUrl(job.fullName(), response.value(), start, job.windowEnd());
                        store.progress(job, Phase.COMMITS, first, job.windowEnd(), response.rateLimitedUntil(), Counts.NONE);
                    }
                }
                case COMMITS -> {
                    URI url = URI.create(job.nextUrl());
                    if (verifiedPublicFetch) github.requirePublicFeed(url, job.externalId(), "commits");
                    var page = bounded ? github.commits(url, publicOnly) : github.commits(url);
                    recordPage(job, page);
                    Counts counts = bounded ? store.saveCommits(job.repositoryId(), page.items(), job.publicationEpoch())
                            : store.saveCommits(job.repositoryId(), page.items());
                    if (page.next() == null) {
                        startPulls(job, page.rateLimitedUntil(), counts);
                    } else {
                        store.progress(job, Phase.COMMITS, page.next(), job.windowEnd(), page.rateLimitedUntil(), counts);
                    }
                }
                case PULLS -> {
                    URI url = URI.create(job.nextUrl());
                    if (verifiedPublicFetch) github.requirePublicFeed(url, job.externalId(), "pulls");
                    Instant start = job.pullsWindowStart() != null ? job.pullsWindowStart()
                            : since(job, job.pullsSyncedThrough(), job.windowEnd());
                    var page = bounded ? github.pulls(url, start, job.windowEnd(), publicOnly, true, job.plan().backfill())
                            : github.pulls(url, start, job.windowEnd());
                    recordPage(job, page);
                    Counts counts = bounded ? store.savePulls(job.repositoryId(), page.items(), job.publicationEpoch())
                            : store.savePulls(job.repositoryId(), page.items());
                    if (page.next() == null) {
                        store.completeFeed(job);
                    }
                    store.progress(job, page.next() == null ? Phase.DONE : Phase.PULLS,
                            page.next(), job.windowEnd(), page.rateLimitedUntil(), counts);
                }
                case RECENT_PULLS -> {
                    // A process change restarts the unstable listing at its first page with the original bounds.
                    URI url = worker.equals(job.recentWorker()) ? URI.create(job.nextUrl())
                            : github.recentPullsUrl(resource(job), job.plan().pageSize());
                    if (verifiedPublicFetch) github.requirePublicFeed(url, job.externalId(), "pulls");
                    var page = github.recentPulls(url, job.pullsWindowStart(), job.windowEnd(), publicOnly);
                    recordPage(job, page);
                    Counts counts = store.savePulls(job.repositoryId(), page.items(), job.publicationEpoch());
                    if (page.next() == null) {
                        store.finishRecent(job, false, counts, page.rateLimitedUntil());
                    } else {
                        store.recentWorker(job, worker);
                        store.progress(job, Phase.RECENT_PULLS, page.next(), job.windowEnd(), page.rateLimitedUntil(), counts);
                    }
                }
                case DONE -> throw new IllegalStateException("Completed sync run was selected.");
            }
        } catch (GitHubQuota.Deferred deferred) {
            store.deferReservedRequest(job, deferred.retryAt);
        } catch (GitHubClient.PublicFetchAuthorizationFailure failure) {
            store.publicationRetry(job.repositoryId(), Instant.now().plusSeconds(120), false, true);
            store.pause(job, "PAUSED", failure.getMessage(), null, false);
        } catch (GitHubClient.Failure failure) {
            if (bounded && failure.accessLost) {
                store.revokeObservedPublication(job.repositoryId());
            }
            if (failure.retryAt != null) {
                store.pause(job, "RATE_LIMITED", failure.getMessage(), failure.retryAt, !failure.scopeLimited);
            } else if (failure.transientFailure && job.attempts() < 4) {
                long jitter = java.util.concurrent.ThreadLocalRandom.current().nextLong(5);
                store.pause(job, "RETRYING", failure.getMessage(),
                        Instant.now().plusSeconds((15L << job.attempts()) + jitter), false);
            } else if (bounded && failure.transientFailure) {
                store.pause(job, "PAUSED", failure.getMessage(), null, false);
            } else {
                store.pause(job, "FAILED", failure.getMessage(), null, false);
            }
        } catch (DateTimeException | IllegalArgumentException malformed) {
            store.pause(job, "FAILED", "GitHub returned an invalid record or page.", null, false);
        }
    }

    private void acceptMetadata(long id, String externalId, Long epoch, GitHubClient.Metadata metadata) {
        if ((epoch != null && externalId == null) || (externalId != null && !externalId.equals(metadata.externalId())) || (epoch != null && metadata.privateRepo())) {
            throw new GitHubClient.Failure("Repository identity or public visibility changed.", null, false, true);
        }
        store.metadata(id, metadata);
        if (epoch != null) {
            store.verifyPublication(id, epoch);
        }
    }

    private void startPulls(Job job, Instant rateLimit, Counts counts) {
        store.completeFeed(job);
        URI pulls = job.plan() == null ? github.pullsUrl(job.fullName()) : github.pullsUrl(resource(job),
                job.plan().pageSize(), job.plan().backfill());
        store.progress(job, Phase.PULLS, pulls, job.windowEnd(), rateLimit, counts);
    }

    private void recordPage(Job job, GitHubClient.Page<?> page) {
        if (job.plan() == null) {
            return;
        }
        if (page.received() > job.plan().pageSize()) {
            throw new GitHubClient.Failure("GitHub returned more records than requested.");
        }
        store.countPage(job, page.received());
        if (job.publicationEpoch() != null) {
            store.verifyPublication(job.repositoryId(), job.publicationEpoch());
        }
    }

    static boolean budgetReached(Job job, Instant now) {
        var plan = job.plan();
        boolean page = job.phase() == Phase.COMMITS || job.phase() == Phase.PULLS || job.phase() == Phase.RECENT_PULLS;
        return plan.requests() >= plan.requestBudget()
                || (page && (plan.pages() >= plan.pageBudget() || plan.recordBudget() - plan.records() < plan.pageSize()))
                || (plan.sliceStarted() != null
                        && !now.plusSeconds(20).isBefore(plan.sliceStarted().plusSeconds(plan.executionSeconds())));
    }

    private static String resource(Job job) {
        return job.externalId() == null ? job.fullName() : job.externalId();
    }

    static Instant since(Job job, Instant watermark, Instant windowEnd) {
        var plan = job.plan();
        if (watermark != null && (plan == null || !plan.backfill())) {
            return watermark.minus(10, ChronoUnit.MINUTES);
        }
        return plan != null && plan.startDate() != null ? plan.startDate()
                : windowEnd.minus(plan == null ? 30 : plan.lookbackDays(), ChronoUnit.DAYS);
    }
}
