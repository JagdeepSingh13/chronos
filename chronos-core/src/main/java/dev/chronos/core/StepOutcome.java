package dev.chronos.core;

import java.util.Map;
import java.util.Objects;

public sealed interface StepOutcome {
    String step();

    enum Kind { TRANSIENT, PERMANENT, UNCERTAIN, RETRYABLE_UNKNOWN }

    record Success(String step, Map<String, String> output) implements StepOutcome {
        public Success {
            output = Map.copyOf(output);
        }

        public Success(String step) {
            this(step, Map.of());
        }
    }

    record Failure(String step, String reason, Kind kind) implements StepOutcome {
        public Failure {
            Objects.requireNonNull(kind);
            if (reason.isBlank()) throw new IllegalArgumentException("Failure reason must not be blank");
        }

        public Failure(String step, String reason) {
            this(step, reason, Kind.PERMANENT);
        }
    }
}
