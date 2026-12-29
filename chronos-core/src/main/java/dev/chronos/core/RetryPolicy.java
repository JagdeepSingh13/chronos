package dev.chronos.core;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/** The initial call counts as attempt one. Crash replay requires explicit idempotency. */
public record RetryPolicy(int maxAttempts, Duration delay, Duration maxDelay, boolean idempotent) {
    public static final RetryPolicy ONCE = new RetryPolicy(1, Duration.ZERO);

    /** Preserve fixed-delay retries for existing workflows. */
    public RetryPolicy(int maxAttempts, Duration delay) {
        this(maxAttempts, delay, delay, false);
    }

    public RetryPolicy {
        if (maxAttempts < 1 || delay.isNegative() || delay.compareTo(maxDelay) > 0
                || (delay.isZero() && !maxDelay.isZero()) || maxDelay.compareTo(Duration.ofDays(36500)) > 0
                || delay.getNano() % 1_000_000 != 0 || maxDelay.getNano() % 1_000_000 != 0) {
            throw new IllegalArgumentException("Invalid retry limit or delay range");
        }
    }

    /** Equal jitter with the initial delay as a floor. Sample once and persist the deadline. */
    public long delayMillis(int failedAttempt) {
        if (failedAttempt < 1) throw new IllegalArgumentException("Attempts start at one");
        long base = delay.toMillis();
        long cap = maxDelay.toMillis();
        long upper = base;
        for (int i = 1; i < failedAttempt && upper < cap; i++) {
            upper = Math.min(cap, upper * 2);
        }
        return ThreadLocalRandom.current().nextLong(Math.max(base, upper / 2), upper + 1);
    }
}
