package dev.chronos.boot.annotation;

import java.lang.annotation.*;

/** A synchronous operation. Give it a stable id to allow Java method renames. */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Step {
    int order();
    String id() default "";
}
