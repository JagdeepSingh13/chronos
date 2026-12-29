package dev.chronos.boot.workflow;

import dev.chronos.api.Activity;
import dev.chronos.api.StartRequest;
import dev.chronos.boot.annotation.Idempotent;
import dev.chronos.boot.annotation.Retry;
import dev.chronos.boot.annotation.Step;
import dev.chronos.boot.annotation.Workflow;
import dev.chronos.core.StepSpec;
import dev.chronos.core.WorkflowDefinition;
import dev.chronos.core.WorkflowKey;
import dev.chronos.engine.WorkflowCodec;
import dev.chronos.jdbc.JdbcIdempotency;
import java.lang.reflect.Method;
import java.util.*;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.util.ReflectionUtils;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/** Translate each Spring workflow once, at startup. The engine sees ordinary plans and activities. */
public final class AnnotatedWorkflows implements WorkflowCodec {
    private record Input(WorkflowKey key, Class<?> type) {}

    private final Map<Class<?>, Input> inputs = new HashMap<>();
    private final List<WorkflowDefinition> definitions = new ArrayList<>();
    private final List<Activity> activities = new ArrayList<>();
    private final JsonMapper json = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .build();

    private final JdbcIdempotency receipts;

    public AnnotatedWorkflows(ListableBeanFactory beans, JdbcIdempotency receipts) {
        this.receipts = receipts;
        for (String name : beans.getBeanNamesForAnnotation(Workflow.class)) {
            register(beans.getBean(name), beans.findAnnotationOnBean(name, Workflow.class));
        }
    }

    private void register(Object bean, Workflow workflow) {
        var type = AopUtils.getTargetClass(bean);
        var key = new WorkflowKey(workflow.name(), workflow.version());
        var steps = new ArrayList<StepSpec>();
        var outputs = new HashMap<String, Class<?>>();
        Class<?> inputType = null;

        for (var method : orderedSteps(type)) {
            var activity = new MethodActivity(bean, method, key, outputs, this, receipts);
            if (inputType == null) inputType = method.getParameterTypes()[0];
            if (inputType != method.getParameterTypes()[0]) {
                throw new IllegalArgumentException(method + " must take " + inputType.getName() + " first");
            }
            var call = activity.call();
            outputs.put(call.id(), method.getReturnType());
            steps.add(call);
            activities.add(activity);
        }
        definitions.add(new WorkflowDefinition(key, steps));
        inputs.put(type, new Input(key, inputType));
    }

    private List<Method> orderedSteps(Class<?> type) {
        var ordered = new TreeMap<Integer, Method>();
        for (var method : ReflectionUtils.getUniqueDeclaredMethods(type)) {
            if (method.isBridge() || method.isSynthetic()) continue;
            var step = method.getAnnotation(Step.class);
            if (step == null) {
                if (method.isAnnotationPresent(Idempotent.class)) {
                    throw new IllegalArgumentException("@Idempotent requires @Step on " + method);
                }
                if (method.isAnnotationPresent(Retry.class)) {
                    throw new IllegalArgumentException("@Retry requires @Step on " + method);
                }
                continue;
            }
            if (step.order() < 1 || ordered.putIfAbsent(step.order(), method) != null) {
                throw new IllegalArgumentException("Invalid or duplicate step order on " + method);
            }
        }
        if (ordered.isEmpty()) throw new IllegalArgumentException("No @Step methods on " + type.getName());
        return List.copyOf(ordered.values());
    }

    public List<WorkflowDefinition> definitions() { return List.copyOf(definitions); }
    public List<Activity> activities() { return List.copyOf(activities); }

    @Override
    public StartRequest request(Class<?> workflow, String businessKey, Object input) {
        var binding = inputs.get(workflow);
        if (binding == null) throw new IllegalArgumentException("Unregistered workflow: " + workflow.getName());
        if (!binding.type().isInstance(input)) {
            throw new IllegalArgumentException("Expected input of type " + binding.type().getName());
        }
        return new StartRequest(binding.key(), businessKey, encode(input, binding.type()));
    }

    // The envelope preserves the existing storage format and 64 KiB limit.
    Map<String, String> encode(Object value, Class<?> type) {
        var payload = Map.of("json", json.writeValueAsString(Objects.requireNonNull(value)));
        decode(payload, type); // Check that the next JVM can read this value before saving it.
        return payload;
    }

    @Override
    public <T> T decode(Map<String, String> payload, Class<T> type) {
        var encoded = payload.get("json");
        if (encoded == null) throw new IllegalArgumentException("Expected an annotated workflow payload");
        return Objects.requireNonNull(json.readValue(encoded, type));
    }
}
