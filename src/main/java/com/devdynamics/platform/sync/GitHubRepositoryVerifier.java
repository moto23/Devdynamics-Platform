package com.devdynamics.platform.sync;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class GitHubRepositoryVerifier {
    private final GitHubClient github;
    private final SyncStore store;

    GitHubRepositoryVerifier(GitHubClient github, SyncStore store) {
        this.github = github;
        this.store = store;
    }

    @Transactional(noRollbackFor = ResponseStatusException.class)
    public VerifiedRepository verify(String fullName) {
        if (!store.canStartGitHubRequest()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GitHub verification is busy or rate limited.");
        }
        try {
            var response = github.metadata(fullName);
            store.deferGitHubRequests(response.rateLimitedUntil());
            var metadata = response.value();
            return new VerifiedRepository(metadata.externalId(), metadata.defaultBranch(), metadata.privateRepo());
        } catch (GitHubClient.Failure failure) {
            if (!failure.scopeLimited) store.deferGitHubRequests(failure.retryAt);
            throw new ResponseStatusException(failure.retryAt != null || failure.transientFailure
                    ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.UNPROCESSABLE_ENTITY,
                    failure.accessLost ? "GitHub repository is unavailable or inaccessible."
                            : "GitHub could not verify the repository.");
        } catch (GitHubQuota.Deferred deferred) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "GitHub verification is waiting for its request budget.");
        }
    }

    public record VerifiedRepository(String externalId, String defaultBranch, boolean privateRepository) {}
}
