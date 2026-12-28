package dev.chronos.core;

import java.time.Duration;

/** The initial call counts as attempt one. */
public record RetryPolicy(int maxAttempts, Duration delay) {
    public static final RetryPolicy ONCE = new RetryPolicy(1, Duration.ZERO);

    public RetryPolicy {
        if (maxAttempts < 1 || delay.isNegative()) throw new IllegalArgumentException("Invalid retry policy");
    }
}
