package dev.chronos.core;

import java.time.Duration;
import java.util.Objects;

public sealed interface StepSpec {
    String id();

    record Call(
        String id, 
        String handler, 
        RetryPolicy retry, 
        Call compensation, 
        String binding
    ) implements StepSpec {

        public Call(String id, String handler, RetryPolicy retry, Call compensation) {
            this(id, handler, retry, compensation, "");
        }

        public Call(String id, String handler, RetryPolicy retry) {
            this(id, handler, retry, null);
        }

        public Call {
            if (id.isBlank() || handler.isBlank()) throw new IllegalArgumentException("Missing step ID or handler");
            Objects.requireNonNull(retry);
            Objects.requireNonNull(binding);
            if (compensation != null && compensation.compensation() != null)
                throw new IllegalArgumentException("Cannot compensate a compensation");
        }
    }

    record Wait(
        String id, 
        String signal, 
        Duration timeout, 
        boolean failOnTimeout
    ) implements StepSpec {
        
        public Wait(String id, String signal, Duration timeout) {
            this(id, signal, timeout, true);
        }

        public static Wait timer(String id, Duration delay) {
            return new Wait(id, null, delay, false);
        }

        public Wait {
            if (id.isBlank() || (signal == null ? failOnTimeout : signal.isBlank())
                    || timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.getNano() % 1_000_000 != 0
                    || timeout.compareTo(Duration.ofDays(36500)) > 0) {
                throw new IllegalArgumentException("Invalid wait ID, signal or duration");
            }
        }
    }
}
