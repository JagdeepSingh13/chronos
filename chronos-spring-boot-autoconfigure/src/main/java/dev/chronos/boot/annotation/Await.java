package dev.chronos.boot.annotation;

import java.lang.annotation.*;

/** Pause before this step. An omitted signal creates a timer. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Await {
    String id();
    String timeout();
    String signal() default "";
    boolean continueOnTimeout() default false;
}
