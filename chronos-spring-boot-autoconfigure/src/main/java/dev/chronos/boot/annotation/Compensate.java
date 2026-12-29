package dev.chronos.boot.annotation;

import java.lang.annotation.*;

/** A corrective method for a successful forward step, referenced by its stable ID. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Compensate {
    String value();
    String id() default "";
}
