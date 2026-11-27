package com.devdynamics.platform.registry;

import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import com.devdynamics.platform.search.SearchRevision;

@Service
@Transactional(readOnly = true)
class RepositoryRegistry {
    private final TrackedRepositoryStore store;
    private final SearchRevision search;

    RepositoryRegistry(TrackedRepositoryStore store, SearchRevision search) {
        this.store = store;
        this.search = search;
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
        try {
            return store.saveAndFlush(new TrackedRepository(fullName));
        } catch (DataIntegrityViolationException failure) {
            if (failure.getCause() instanceof ConstraintViolationException violation
                    && "uq_repository_provider_full_name".equals(violation.getConstraintName())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Repository is already registered.", failure);
            }
            throw failure;
        }
    }

    @Transactional
    TrackedRepository update(long id, String nickname, String notes, boolean pinned, Integer syncIntervalMinutes) {
        TrackedRepository repository = get(id);
        repository.updateSettings(nickname, notes, pinned, syncIntervalMinutes);
        return repository;
    }

    @Transactional
    TrackedRepository setActive(long id, boolean active) {
        TrackedRepository repository = get(id);
        if (repository.isActive() != active) {
            repository.setActive(active);
            store.flush();
            search.changed();
        }
        return repository;
    }

    @Transactional
    void delete(long id) {
        store.delete(get(id));
        store.flush();
        search.changed();
    }
}
