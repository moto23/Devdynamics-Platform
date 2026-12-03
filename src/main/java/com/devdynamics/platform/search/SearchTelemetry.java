package com.devdynamics.platform.search;

import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

@Component
public class SearchTelemetry {
    private final boolean enabled;
    private final Counter staleFallback;
    private final Counter unavailableFallback;
    private volatile boolean available;
    private volatile boolean current;
    private volatile double rebuiltAt = Double.NaN;
    private volatile Long revisionLag;

    SearchTelemetry(MeterRegistry meters, @Value("${devdynamics.search.enabled:false}") boolean enabled) {
        this.enabled = enabled;
        staleFallback = meters.counter("devdynamics.search.fallback", "reason", "stale");
        unavailableFallback = meters.counter("devdynamics.search.fallback", "reason", "unavailable");
        Gauge.builder("devdynamics.search.enabled", this, self -> self.enabled ? 1 : 0).register(meters);
        Gauge.builder("devdynamics.search.available", this, self -> self.available ? 1 : 0).register(meters);
        Gauge.builder("devdynamics.search.current", this, self -> self.current ? 1 : 0).register(meters);
        Gauge.builder("devdynamics.search.rebuilt.timestamp.seconds", this, self -> self.rebuiltAt).register(meters);
        Gauge.builder("devdynamics.search.revision.lag", this, self -> {
            var lag = self.revisionLag;
            return lag == null ? Double.NaN : lag.doubleValue();
        }).register(meters);
    }

    void observed(boolean available, boolean current) {
        this.current = current;
        this.available = available;
        if (!available) revisionLag = null;
    }

    void revisionLag(Long lag) {
        revisionLag = lag;
    }

    void rebuilt() {
        rebuiltAt = Instant.now().getEpochSecond();
        revisionLag = 0L;
        observed(true, true);
    }

    void fallback(boolean unavailable) {
        observed(!unavailable, false);
        (unavailable ? unavailableFallback : staleFallback).increment();
    }

    public Status status() {
        return new Status(enabled, available, current, revisionLag,
                Double.isNaN(rebuiltAt) ? null : Instant.ofEpochSecond((long) rebuiltAt));
    }

    public record Status(boolean enabled, boolean available, boolean current, Long revisionLag, Instant lastRebuild) {}
}
