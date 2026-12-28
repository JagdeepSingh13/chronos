package dev.chronos.core;

/** A report about one step. The run decides whether it can accept the report. */
public sealed interface StepOutcome {
    String step();

    record Success(String step) implements StepOutcome {}

    record Failure(String step, String reason) implements StepOutcome {
        public Failure {
            if (reason.isBlank()) {
                throw new IllegalArgumentException("Failure reason must not be blank");
            }
        }
    }
}
