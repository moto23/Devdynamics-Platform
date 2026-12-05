package com.devdynamics.platform.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.devdynamics.platform.sync.SyncStore.Counts;
import com.devdynamics.platform.sync.SyncStore.Job;
import com.devdynamics.platform.sync.SyncStore.Phase;
import com.devdynamics.platform.sync.SyncStore.Plan;

class BoundedSyncTest {
    private static final Instant END = Instant.parse("2026-11-23T09:00:00Z");
    private static final URI PAGE = URI.create("https://api.github.com/repositories/23/commits?per_page=25&page=2");
    private static final URI NEXT = URI.create("https://api.github.com/repositories/23/commits?per_page=25&page=3");
    private final SyncStore store = mock(SyncStore.class);
    private final GitHubClient github = mock(GitHubClient.class);
    private final RepositorySync worker = new RepositorySync(store, github);

    @Test
    void explicitBackfillUsesItsOwnStartAndRegularSyncKeepsItsOverlap() {
        Instant start = END.minus(300, ChronoUnit.DAYS);
        Instant watermark = END.minus(1, ChronoUnit.DAYS);
        var backfill = job(new Plan(true, start, 30, 10, 8, 100, 300, null, 0, 0, 0));
        var regular = job(new Plan(false, null, 120, 10, 8, 100, 300, null, 0, 0, 0));
        assertEquals(start, RepositorySync.since(backfill, watermark, END));
        assertEquals(END.minus(120, ChronoUnit.DAYS), RepositorySync.since(regular, null, END));
        assertEquals(watermark.minusSeconds(600), RepositorySync.since(regular, watermark, END));
    }

    @Test
    void budgetChecksReserveAWholePageAndRequestTimeBeforeIssuingNetworkCalls() {
        var paused = job(new Plan(true, null, 30, 10, 8, 25, 300, null, 2, 1, 1));
        when(store.next()).thenReturn(Optional.of(paused));
        assertTrue(worker.processNext());
        verify(store).budgetPause(paused);
        verifyNoInteractions(github);
        assertTrue(RepositorySync.budgetReached(job(new Plan(true, null, 30, 3, 8, 100, 300,
                null, 3, 0, 0)), END));
        assertTrue(RepositorySync.budgetReached(job(new Plan(true, null, 30, 10, 1, 100, 300,
                null, 2, 1, 0)), END));
        assertTrue(RepositorySync.budgetReached(job(new Plan(true, null, 30, 10, 8, 100, 30,
                END.minusSeconds(10), 2, 0, 0)), END));
        assertFalse(RepositorySync.budgetReached(job(new Plan(true, null, 30, 10, 8, 25, 30,
                END.minusSeconds(9), 2, 0, 0)), END));
    }

    @Test
    void replacementWorkerRetriesThePersistedPageAndOnlyAdvancesAfterItStores() {
        Job saved = job(new Plan(true, null, 30, 10, 8, 25, 300, null, 0, 0, 0));
        when(store.next()).thenReturn(Optional.of(saved), Optional.of(saved));
        when(github.commits(PAGE, false)).thenThrow(new GitHubClient.Failure("Temporary error.", null, true))
                .thenReturn(new GitHubClient.Page<>(List.of(), NEXT, null, 25));
        when(store.saveCommits(23, List.of(), null)).thenReturn(Counts.NONE);
        assertTrue(worker.processNext());
        verify(store, never()).completeFeed(saved);
        verify(store, never()).countPage(saved, 25);
        assertTrue(new RepositorySync(store, github).processNext());
        var order = inOrder(store);
        order.verify(store).saveCommits(23, List.of(), null);
        order.verify(store).progress(saved, Phase.COMMITS, NEXT, END, null, Counts.NONE);
    }

    @Test
    void publicationVisibilityRequiresDedicatedMetadataAndRevokesOnLostAccess() {
        var approved = new SyncStore.PublicationCheck(23, "owner/project", "23", 7);
        when(store.duePublicationCheck()).thenReturn(Optional.of(approved), Optional.of(approved));
        when(github.visibility("owner/project")).thenReturn(new GitHubClient.Fetched<>(
                new GitHubClient.Metadata("23", null, null, "main", false), null))
                .thenThrow(new GitHubClient.Failure("Not found.", null, false, true));
        worker.refreshPublication();
        verify(store).verifyPublication(23, 7);
        worker.refreshPublication();
        verify(store).revokeObservedPublication(23);
        verify(github, never()).metadata("owner/project", false);
    }

    @Test
    void visibilityChangingToPrivateOrAnotherRepositoryRevokesTheApproval() {
        var check = new SyncStore.PublicationCheck(23, "owner/project", "23", 7);
        when(store.duePublicationCheck()).thenReturn(Optional.of(check));
        when(github.visibility("owner/project")).thenReturn(
                new GitHubClient.Fetched<>(new GitHubClient.Metadata("23", null, null, "main", true), null),
                new GitHubClient.Fetched<>(new GitHubClient.Metadata("42", null, null, "main", false), null));
        worker.refreshPublication();
        worker.refreshPublication();
        verify(store, org.mockito.Mockito.times(2)).revokeObservedPublication(23);
        verify(store, never()).verifyPublication(23, 7);
    }

    @Test
    void authenticatedPageWaitsForCurrentVerificationAndRetainsTheRowEpoch() {
        var saved = new Job(1, 23, Phase.COMMITS, PAGE.toString(), END, 0, "owner/project", true,
                null, null, new Plan(true, null, 7, 9, 7, 700, 90, null, 1, 0, 0),
                "23", 7L, true, null, null);
        when(store.next()).thenReturn(Optional.of(saved), Optional.of(saved));
        when(github.authenticatedPublicFetchEnabled()).thenReturn(true);
        when(store.hasCurrentPublicFetchVerification(saved)).thenReturn(false, true);
        var rows = List.of(new GitHubClient.Commit("abc", "Fixture", "Fixture", END, null));
        when(github.commits(PAGE, true)).thenReturn(new GitHubClient.Page<>(rows, NEXT, null));
        when(store.saveCommits(23, rows, 7L)).thenReturn(Counts.NONE);
        assertTrue(worker.processNext());
        verify(store).waitForPublicFetchVerification(saved);
        verify(github, never()).commits(PAGE, true);
        verify(store, never()).beginRequest(saved);
        assertTrue(worker.processNext());
        var order = inOrder(github, store);
        order.verify(github).requirePublicFeed(PAGE, "23", "commits");
        order.verify(github).commits(PAGE, true);
        verify(store, never()).verifyPublication(23, 7);
        order.verify(store).saveCommits(23, rows, 7L);
        order.verify(store).progress(saved, Phase.COMMITS, NEXT, END, null, Counts.NONE);
    }

    @Test
    void aReplacementWorkerRewindsTheMovingPullFeedWithoutCompletingTheWatermark() {
        URI first = URI.create("https://api.github.com/repositories/23/pulls?sort=updated&per_page=25");
        Instant start = END.minusSeconds(3600);
        var resumed = new Job(1, 23, Phase.RECENT_PULLS, NEXT.toString(), END, 0, "owner/project", true,
                null, start, new Plan(false, null, 30, 9, 7, 25, 300, null, 3, 0, 0),
                "23", 1L, true, null, start, true, UUID.randomUUID());
        when(store.next()).thenReturn(Optional.of(resumed));
        when(github.recentPullsUrl("23", 25)).thenReturn(first);
        when(github.recentPulls(first, start, END, true)).thenReturn(new GitHubClient.Page<>(List.of(), null, null));
        when(store.savePulls(23, List.of(), 1L)).thenReturn(Counts.NONE);
        assertTrue(worker.processNext());
        verify(store).finishRecent(resumed, false, Counts.NONE, null);
        verify(store, never()).completeFeed(resumed);
        verify(github, never()).recentPulls(NEXT, start, END, true);
    }

    private static Job job(Plan plan) {
        return new Job(1, 23, Phase.COMMITS, PAGE.toString(), END, 0,
                "owner/project", true, null, null, plan, "23", null, false, null, null);
    }
}
