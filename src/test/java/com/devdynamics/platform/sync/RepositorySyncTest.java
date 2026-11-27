package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.devdynamics.platform.sync.SyncStore.Counts;
import com.devdynamics.platform.sync.SyncStore.Job;
import com.devdynamics.platform.sync.SyncStore.Phase;

class RepositorySyncTest {
    private static final Instant WINDOW = Instant.parse("2026-01-05T00:00:00Z");
    private static final URI PAGE_ONE = URI.create("https://api.github.com/repos/owner/project/commits?page=1&sha=fixed");
    private static final URI PAGE_TWO = URI.create("https://api.github.com/repos/owner/project/commits?page=2&sha=fixed");
    private final SyncStore store = mock(SyncStore.class);
    private final GitHubClient github = mock(GitHubClient.class);
    private final RepositorySync sync = new RepositorySync(store, github);

    @Test
    void checkpointSurvivesRateLimitAndOnlyFinalPageAdvancesCommitWatermark() {
        Job initial = job(Phase.COMMITS, PAGE_ONE);
        Job resumed = job(Phase.COMMITS, PAGE_TWO);
        Instant reset = WINDOW.plusSeconds(600);
        URI pulls = URI.create("https://api.github.com/repos/owner/project/pulls");
        when(store.next()).thenReturn(Optional.of(initial), Optional.of(resumed), Optional.of(resumed));
        when(github.commits(PAGE_ONE)).thenReturn(new GitHubClient.Page<>(List.of(), PAGE_TWO, reset));
        when(github.commits(PAGE_TWO)).thenThrow(new GitHubClient.Failure("GitHub rate limit reached.", reset, false))
                .thenReturn(new GitHubClient.Page<>(List.of(), null, null));
        when(github.pullsUrl("owner/project")).thenReturn(pulls);
        when(store.saveCommits(23, List.of())).thenReturn(Counts.NONE);

        assertTrue(sync.processNext());
        assertTrue(sync.processNext());
        verify(store).progress(initial, Phase.COMMITS, PAGE_TWO, WINDOW, reset, Counts.NONE);
        verify(store).pause(resumed, "RATE_LIMITED", "GitHub rate limit reached.", reset, true);
        verify(store, never()).completeFeed(initial);
        verify(store, never()).completeFeed(resumed);

        assertTrue(sync.processNext());
        var ordered = inOrder(store);
        ordered.verify(store).completeFeed(resumed);
        ordered.verify(store).progress(resumed, Phase.PULLS, pulls, WINDOW, null, Counts.NONE);
    }

    @Test
    void failedPullPageDoesNotAdvanceThePullWatermark() {
        URI page = URI.create("https://api.github.com/repos/owner/project/pulls?page=3");
        Job job = job(Phase.PULLS, page);
        when(store.next()).thenReturn(Optional.of(job));
        when(github.pulls(page, WINDOW.minusSeconds(30 * 86_400L), WINDOW))
                .thenThrow(new GitHubClient.Failure("GitHub returned HTTP 404."));

        assertTrue(sync.processNext());
        verify(store).pause(job, "FAILED", "GitHub returned HTTP 404.", null, false);
        verify(store, never()).completeFeed(job);
    }

    private Job job(Phase phase, URI page) {
        return new Job(1, 23, phase, page.toString(), WINDOW, 0, "owner/project", true, null, null);
    }
}
