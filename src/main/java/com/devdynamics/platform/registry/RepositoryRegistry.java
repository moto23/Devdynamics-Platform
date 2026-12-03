package com.devdynamics.platform.registry;

import java.util.Objects;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.search.SearchRevision;
import com.devdynamics.platform.operator.OperatorAudit;
import com.devdynamics.platform.sync.GitHubRepositoryVerifier.VerifiedRepository;

@Service
@Transactional(readOnly = true)
class RepositoryRegistry {
    private final TrackedRepositoryStore store;
    private final SearchRevision search;
    private final OperatorAudit audit;

    RepositoryRegistry(TrackedRepositoryStore store, SearchRevision search, OperatorAudit audit) {
        this.store = store;
        this.search = search;
        this.audit = audit;
    }

    Page<TrackedRepository> list(boolean includeInactive, boolean githubOnly, String searchText, Pageable page) {
        if (githubOnly || !searchText.isBlank()) {
            return store.filter(includeInactive, githubOnly, searchText.strip(), page);
        }
        return includeInactive ? store.findAll(page) : store.findByActiveTrue(page);
    }

    TrackedRepository get(long id) {
        return store.findById(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository not found."));
    }

    @Transactional
    TrackedRepository create(String fullName) {
        return create(fullName, null);
    }

    @Transactional
    TrackedRepository create(String fullName, VerifiedRepository verified) {
        var repository = new TrackedRepository(fullName);
        if (verified != null) {
            repository.verified(verified.externalId(), verified.defaultBranch(), verified.privateRepository());
        }
        try {
            return store.saveAndFlush(repository);
        } catch (DataIntegrityViolationException failure) {
            if (failure.getCause() instanceof ConstraintViolationException violation
                    && ("uq_repository_provider_full_name".equals(violation.getConstraintName())
                        || "uq_repository_provider_external_id".equals(violation.getConstraintName()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Repository is already registered.", failure);
            }
            throw failure;
        }
    }

    @Transactional
    TrackedRepository update(long id, String nickname, String notes, boolean pinned, Integer syncIntervalMinutes,
                             boolean browser) {
        TrackedRepository repository = get(id);
        requireOperatorGitHub(repository, browser);
        if (!Objects.equals(repository.getSyncIntervalMinutes(), syncIntervalMinutes)) {
            audit.scheduleChanged(browser, id);
        }
        repository.updateSettings(nickname, notes, pinned, syncIntervalMinutes);
        return repository;
    }

    @Transactional
    TrackedRepository setActive(long id, boolean active, boolean browser) {
        TrackedRepository repository = get(id);
        requireOperatorGitHub(repository, browser);
        if (repository.isActive() != active) {
            repository.setActive(active);
            store.flush();
            search.changed();
        }
        return repository;
    }

    private static void requireOperatorGitHub(TrackedRepository repository, boolean browser) {
        if (browser && !"github".equals(repository.getProvider())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "GitHub repository not found.");
        }
    }

    @Transactional
    void delete(long id) {
        store.delete(get(id));
        store.flush();
        search.changed();
    }

    @Transactional
    void deleteConfirmed(long id, String confirmation) {
        TrackedRepository repository = store.findLocked(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository not found."));
        if (!"github".equals(repository.getProvider()) || repository.isActive()
                || !repository.getFullName().equals(confirmation)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Deactivate the repository and confirm its full name.");
        }
        store.delete(repository);
        store.flush();
        search.changed();
    }
}
