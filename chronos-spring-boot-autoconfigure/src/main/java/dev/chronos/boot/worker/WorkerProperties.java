package dev.chronos.boot.worker;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param enabled Start background polling when Spring starts.
 * @param concurrency Maximum simultaneous attempts per application instance.
 * @param pollInterval Delay between idle polls.
 * @param leaseDuration Ownership duration for a claimed task.
 */
@ConfigurationProperties(prefix = "chronos.worker", ignoreUnknownFields = false)
public record WorkerProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("2") int concurrency,
        @DefaultValue("500ms") Duration pollInterval,
        @DefaultValue("5m") Duration leaseDuration) {

    public WorkerProperties {
        if (concurrency < 1)
            throw new IllegalArgumentException("Worker concurrency must be positive");
        if (pollInterval.toMillis() < 1)
            throw new IllegalArgumentException("Poll interval must be at least 1 ms");
        if (leaseDuration.toMillis() < 3)
            throw new IllegalArgumentException("Lease duration must be at least 3 ms");
    }

    public Duration heartbeatInterval() {
        return leaseDuration.dividedBy(3);
    }
}
