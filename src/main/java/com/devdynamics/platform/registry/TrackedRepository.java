package com.devdynamics.platform.registry;

import java.time.Instant;
import java.util.Locale;

import org.hibernate.annotations.DynamicUpdate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "tracked_repositories")
@DynamicUpdate
class TrackedRepository {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 30, updatable = false)
    private String provider;

    @Column(nullable = false, length = 140, updatable = false)
    private String fullName;

    @Column(length = 120)
    private String nickname;

    @Column(length = 1000)
    private String notes;

    @Column(nullable = false)
    private boolean pinned;

    private Integer syncIntervalMinutes;

    @Column(nullable = false)
    private boolean active;

    @Column(length = 100)
    private String externalId;

    @Column(length = 255)
    private String defaultBranch;

    @Column(nullable = false)
    private boolean privateRepository;

    @Column(nullable = false, updatable = false)
    private Instant addedAt;

    protected TrackedRepository() {
    }

    TrackedRepository(String fullName) {
        this.provider = "github";
        this.fullName = fullName.toLowerCase(Locale.ROOT);
        this.active = true;
        this.addedAt = Instant.now();
    }

    void updateSettings(String nickname, String notes, boolean pinned, Integer syncIntervalMinutes) {
        this.nickname = nickname;
        this.notes = notes;
        this.pinned = pinned;
        this.syncIntervalMinutes = syncIntervalMinutes;
    }

    void setActive(boolean active) {
        this.active = active;
    }

    void verified(String externalId, String defaultBranch, boolean privateRepository) {
        this.externalId = externalId;
        this.defaultBranch = defaultBranch;
        this.privateRepository = privateRepository;
    }

    Long getId() { return id; }
    String getProvider() { return provider; }
    String getFullName() { return fullName; }
    String getNickname() { return nickname; }
    String getNotes() { return notes; }
    boolean isPinned() { return pinned; }
    Integer getSyncIntervalMinutes() { return syncIntervalMinutes; }
    boolean isActive() { return active; }
    Instant getAddedAt() { return addedAt; }
}
