package dev.chronos.api;

import java.util.Map;
import java.util.Objects;

/** Evidence supplied by an authorized operator after reconciling the receiver's records. */
public record ReviewDecision(long revision, String operator, String evidence, Result result,
                             Map<String, String> output) {
    public enum Result { CONFIRMED_SUCCESS, CONFIRMED_NO_EFFECT }

    public ReviewDecision {
        Objects.requireNonNull(result);
        output = Map.copyOf(output);
        if (revision < 0 || operator.isBlank() || evidence.isBlank()
                || (result == Result.CONFIRMED_NO_EFFECT && !output.isEmpty()))
            throw new IllegalArgumentException("Invalid review evidence or output");
    }
}
