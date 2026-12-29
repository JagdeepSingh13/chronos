package dev.chronos.boot.annotation;

import dev.chronos.boot.ChronosAutoConfiguration;
import java.lang.annotation.*;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;

/** Explicitly import Chronos in contexts without Boot's automatic discovery. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ImportAutoConfiguration(ChronosAutoConfiguration.class)
public @interface EnableChronos {
    
}
