package com.devdynamics.platform.registry;

import java.util.Optional;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Lock;

import jakarta.persistence.LockModeType;

interface TrackedRepositoryStore extends JpaRepository<TrackedRepository, Long> {
    Page<TrackedRepository> findByActiveTrue(Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from TrackedRepository r where r.id = :id")
    Optional<TrackedRepository> findLocked(long id);

    @Query("""
            select r from TrackedRepository r
            where (:includeInactive = true or r.active = true)
                and (:githubOnly = false or r.provider = 'github')
                and (locate(lower(:text), lower(r.fullName)) > 0
                     or locate(lower(:text), lower(coalesce(r.nickname, ''))) > 0)
            """)
    Page<TrackedRepository> filter(boolean includeInactive, boolean githubOnly, String text, Pageable pageable);
}
