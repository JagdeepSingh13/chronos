package dev.chronos.core;

import java.time.Duration;
import java.util.Objects;

public sealed interface StepSpec {
    String id();

    record Call(String id, String handler, RetryPolicy retry) implements StepSpec {
        public Call {
            if (id.isBlank() || handler.isBlank()) throw new IllegalArgumentException("Missing step ID or handler");
            Objects.requireNonNull(retry);
        }
    }

    record Wait(String id, String signal, Duration timeout) implements StepSpec {
        public Wait {
            if (id.isBlank() || signal.isBlank() || !timeout.isPositive()) {
                throw new IllegalArgumentException("A wait needs an ID, signal and positive timeout");
            }
        }
    }
}
