package com.devdynamics.platform.analytics;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SnapshotController {
    private final PublicSnapshot snapshot;

    SnapshotController(PublicSnapshot snapshot) {
        this.snapshot = snapshot;
    }

    @GetMapping(value = "/api/public/snapshot", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<byte[]> snapshot() {
        try {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .contentType(MediaType.APPLICATION_JSON).body(snapshot.export());
        } catch (PublicSnapshot.SnapshotLimit limit) {
            return ResponseEntity.status(503).cacheControl(CacheControl.noStore()).build();
        }
    }
}
