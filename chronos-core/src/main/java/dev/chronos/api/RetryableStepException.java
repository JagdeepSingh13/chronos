package dev.chronos.api;

/** Throw only when the operation is known to be safe to attempt again. */
public final class RetryableStepException extends RuntimeException {
    public RetryableStepException(String message) {
        super(message);
    }
}
