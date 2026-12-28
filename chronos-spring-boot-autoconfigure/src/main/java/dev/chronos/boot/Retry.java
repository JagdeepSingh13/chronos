package dev.chronos.boot;

import java.lang.annotation.*;

/** Applies only to RetryableStepException. The first attempt counts toward the limit. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Retry {
    int maxAttempts();
    String delay() default "0s";
}
