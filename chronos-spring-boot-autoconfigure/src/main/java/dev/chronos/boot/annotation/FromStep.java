package dev.chronos.boot.annotation;

import java.lang.annotation.*;

/** Inject the persisted return value of a preceding step by its id. */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface FromStep {
    String value();
}
