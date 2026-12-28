package dev.chronos.engine;

import dev.chronos.api.StartRequest;
import java.util.Map;

/** The host integration knows the Java types. Storage only needs string maps. */
public interface WorkflowCodec {

    StartRequest request(Class<?> workflow, String businessKey, Object input);

    <T> T decode(Map<String, String> payload, Class<T> type);
    
}
