package dev.chronos.boot.worker;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("chronos.worker")
public record WorkerProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("true") boolean migrate,
        @DefaultValue("2") int concurrency,
        @DefaultValue("500ms") Duration pollInterval,
        @DefaultValue("5m") Duration leaseDuration,
        @DefaultValue("1m") Duration heartbeatInterval,
        @DefaultValue("20s") Duration shutdownGrace) {

    public WorkerProperties {
        if (concurrency < 1)
            throw new IllegalArgumentException("Worker concurrency must be positive");
        if (pollInterval.toMillis() < 1)
            throw new IllegalArgumentException("Poll interval must be at least 1 ms");
        if (heartbeatInterval.toMillis() < 1 || heartbeatInterval.toMillis() > leaseDuration.toMillis() / 2) {
            throw new IllegalArgumentException("Heartbeat must be at least 1 ms and at most half the lease duration");
        }
        if (shutdownGrace.isNegative())
            throw new IllegalArgumentException("Shutdown grace cannot be negative");
    }
}
