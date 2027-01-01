package dev.chronos.boot.annotation;

import java.lang.annotation.*;

/** Protect a step with a durable receipt. Retry limits remain independent. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Idempotent {

    Mode mode() default Mode.JDBC;

    enum Mode {
        /** Join the receipt on the same Spring JDBC DataSource. Suspending it can leave independent effects. */
        JDBC,
        /** Forward ActivityContext.operationId() to a receiver that deduplicates concurrent requests. */
        EXTERNAL
    }
    
}
