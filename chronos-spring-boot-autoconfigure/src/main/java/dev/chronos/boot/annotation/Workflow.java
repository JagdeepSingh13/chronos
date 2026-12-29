package dev.chronos.boot.annotation;

import java.lang.annotation.*;
import org.springframework.stereotype.Component;

/** A Spring component whose ordered steps form a versioned workflow. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Component
public @interface Workflow {
    String name();
    int version() default 1;
}
