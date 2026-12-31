package dev.chronos.boot;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** @param initialize Apply pending migrations at startup. When false, only check schema readiness. */
@ConfigurationProperties(prefix = "chronos.schema", ignoreUnknownFields = false)
public record SchemaProperties(@DefaultValue("true") boolean initialize) {}
