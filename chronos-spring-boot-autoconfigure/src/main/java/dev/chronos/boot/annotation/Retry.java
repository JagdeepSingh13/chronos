package dev.chronos.boot.annotation;

import java.lang.annotation.*;

/** Retries explicit transient failures. Use @Idempotent for crash replay. The first attempt counts toward the limit. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Retry {
    int maxAttempts();
    String delay() default "0s";
    /** Set above delay to enable capped exponential backoff with jitter. */
    String maxDelay() default "";
}
