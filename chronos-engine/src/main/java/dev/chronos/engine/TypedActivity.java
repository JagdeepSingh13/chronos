package dev.chronos.engine;

import dev.chronos.api.Activity;
import java.util.Map;

/** The same binding encodes normal results and validates operator-supplied results. */
public interface TypedActivity extends Activity {
    Map<String, String> encodeResult(Object value);
    void validateResult(Map<String, String> output);
}
