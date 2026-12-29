package dev.chronos.boot;

import java.lang.annotation.*;

/** Retries explicit transient failures. Crash replay requires idempotent=true. The first attempt counts toward the limit. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Retry {
    int maxAttempts();
    String delay() default "0s";
    /** Set above delay to enable capped exponential backoff with jitter. */
    String maxDelay() default "";
    /** Promise that even concurrent duplicate requests are safe and return the same result. */
    boolean idempotent() default false;
}
