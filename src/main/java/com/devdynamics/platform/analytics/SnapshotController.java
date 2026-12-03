package com.devdynamics.platform.analytics;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

@RestController
class SnapshotController {
    private final PublicSnapshot snapshot;
    private final Counter exported;
    private final Counter failed;

    SnapshotController(PublicSnapshot snapshot, MeterRegistry registry) {
        this.snapshot = snapshot;
        exported = registry.counter("devdynamics.snapshot.exports", "outcome", "success");
        failed = registry.counter("devdynamics.snapshot.exports", "outcome", "failure");
    }

    @GetMapping(value = "/api/public/snapshot", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> snapshot() {
        try {
            byte[] content = snapshot.export();
            exported.increment();
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON).body(content);
        } catch (PublicSnapshot.SnapshotLimit limit) {
            failed.increment();
            return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).build();
        } catch (RuntimeException failure) {
            failed.increment();
            throw failure;
        }
    }
}
