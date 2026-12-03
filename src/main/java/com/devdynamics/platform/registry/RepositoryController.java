package com.devdynamics.platform.registry;

import java.net.URI;
import java.time.Instant;
import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.devdynamics.platform.sync.GitHubRepositoryVerifier;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping({RepositoryController.PATH, RepositoryController.OPERATOR_PATH})
class RepositoryController {
    static final String PATH = "/api/v1/repositories";
    static final String OPERATOR_PATH = "/operator/api/repositories";

    private final RepositoryRegistry registry;
    private final GitHubRepositoryVerifier verifier;

    RepositoryController(RepositoryRegistry registry, GitHubRepositoryVerifier verifier) {
        this.registry = registry;
        this.verifier = verifier;
    }

    @GetMapping
    RepositoryPage list(@RequestParam(defaultValue = "false") boolean includeInactive,
                        @RequestParam(defaultValue = "false") boolean githubOnly,
                        @RequestParam(defaultValue = "") @Size(max = 140) String search,
                        @RequestParam(defaultValue = "0") @Min(0) @Max(100_000) int page,
                        @RequestParam(defaultValue = "25") @Min(1) @Max(100) int size) {
        Page<TrackedRepository> result = registry.list(includeInactive, githubOnly, search,
                PageRequest.of(page, size, Sort.by("id")));
        return new RepositoryPage(result.map(RepositoryView::from).getContent(), page, size,
                result.getTotalElements(), result.hasNext());
    }

    @GetMapping("/{id}")
    RepositoryView get(@PathVariable @Positive long id) {
        return RepositoryView.from(registry.get(id));
    }

    @PostMapping
    ResponseEntity<RepositoryView> create(@Valid @RequestBody CreateRepository body, HttpServletRequest request) {
        boolean operator = operatorRequest(request);
        RepositoryView created = RepositoryView.from(operator
                ? registry.create(body.fullName(), verifier.verify(body.fullName())) : registry.create(body.fullName()));
        return ResponseEntity.created(URI.create((operator ? OPERATOR_PATH : PATH) + "/" + created.id())).body(created);
    }

    @PutMapping("/{id}")
    RepositoryView update(@PathVariable @Positive long id, @Valid @RequestBody UpdateSettings request,
                          HttpServletRequest servletRequest) {
        return RepositoryView.from(registry.update(
                id, request.nickname(), request.notes(), request.pinned(), request.syncIntervalMinutes(),
                operatorRequest(servletRequest)));
    }

    @PatchMapping("/{id}/activation")
    RepositoryView setActive(@PathVariable @Positive long id, @Valid @RequestBody Activation request,
                             HttpServletRequest servletRequest) {
        return RepositoryView.from(registry.setActive(id, request.active(), operatorRequest(servletRequest)));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable @Positive long id, HttpServletRequest request,
                @RequestHeader(name = "X-Confirm-Repository", required = false) String confirmation) {
        if (operatorRequest(request)) {
            registry.deleteConfirmed(id, confirmation);
            return;
        }
        registry.delete(id);
    }

    private static boolean operatorRequest(HttpServletRequest request) {
        return request.getRequestURI().startsWith(request.getContextPath() + OPERATOR_PATH);
    }

    record CreateRepository(@NotNull @Pattern(
            regexp = "[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,37}[a-zA-Z0-9])?/(?!\\.{1,2}$)[a-zA-Z0-9._-]{1,100}",
            message = "Use a GitHub repository name in owner/name format.") String fullName) {
    }

    record UpdateSettings(@Size(max = 120) String nickname, @Size(max = 1000) String notes,
                          @NotNull Boolean pinned, @Min(5) @Max(10080) Integer syncIntervalMinutes) {
    }

    record Activation(@NotNull Boolean active) {
    }

    record RepositoryView(Long id, String provider, String fullName, String nickname, String notes,
                          boolean pinned, Integer syncIntervalMinutes, boolean active, Instant addedAt) {
        static RepositoryView from(TrackedRepository repository) {
            return new RepositoryView(repository.getId(), repository.getProvider(), repository.getFullName(),
                    repository.getNickname(), repository.getNotes(), repository.isPinned(),
                    repository.getSyncIntervalMinutes(), repository.isActive(), repository.getAddedAt());
        }
    }

    record RepositoryPage(List<RepositoryView> items, int page, int size, long totalCount, boolean hasNext) {
    }
}
