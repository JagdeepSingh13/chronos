package dev.chronos.api;

/** Request another safe attempt. An external request may have reached the receiver. */
public final class RetryableStepException extends RuntimeException {
    private final boolean refused;

    public RetryableStepException(String message) {
        this(message, false);
    }

    private RetryableStepException(String message, boolean refused) {
        super(message);
        this.refused = refused;
    }

    /** Use only when the receiver confirmed this attempt had no effect. */
    public static RetryableStepException refused(String message) {
        return new RetryableStepException(message, true);
    }

    public boolean confirmedRefusal() { return refused; }
}
