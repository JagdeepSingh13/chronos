package dev.chronos.boot.workflow;

import dev.chronos.engine.TypedActivity;
import dev.chronos.api.ActivityContext;
import dev.chronos.api.RetryableStepException;
import dev.chronos.boot.annotation.FromStep;
import dev.chronos.boot.annotation.Idempotent;
import dev.chronos.boot.annotation.Retry;
import dev.chronos.boot.annotation.Step;
import dev.chronos.boot.annotation.Compensate;
import dev.chronos.core.RetryPolicy;
import dev.chronos.core.StepOutcome;
import dev.chronos.core.StepSpec;
import dev.chronos.core.WorkflowKey;
import dev.chronos.jdbc.JdbcIdempotency;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.util.ReflectionUtils;

/** Bind arguments once, then invoke the actual Spring bean for each attempt. */
final class MethodActivity implements TypedActivity {

    private final JdbcIdempotency receipts;
    private final Idempotent protection;
    private final Object bean;
    private final Method method;
    private final StepSpec.Call call;
    private final Class<?> resultType;
    private final AnnotatedWorkflows workflows;
    private final List<Function<ActivityContext, Object>> arguments = new ArrayList<>();

    MethodActivity(Object bean, Method target, WorkflowKey key, Map<String, Class<?>> outputs,
                   AnnotatedWorkflows workflows, JdbcIdempotency receipts) {
        this.receipts = receipts;
        protection = target.getAnnotation(Idempotent.class);
        this.bean = bean;
        this.workflows = workflows;
        StepValidator.validate(bean, target, protection, receipts);
        resultType = target.getReturnType();
        var step = target.getAnnotation(Step.class);
        String explicit = step == null ? target.getAnnotation(Compensate.class).id() : step.id();
        String id = explicit.isEmpty() ? target.getName() : explicit;
        if (outputs.containsKey(id)) throw new IllegalArgumentException("Duplicate step id on " + target);
        // Qualify local ids by plan. The name length keeps names containing ':' unambiguous.
        String handler = "spring:" + key.name().length() + ":" + key.name() + ":" + key.version() + ":" + id;
        // Pin the Java contract separately so receipt names survive a compatible redeploy.
        StringBuilder binding = new StringBuilder(protection == null ? "NONE" : protection.mode().name());
        for (var parameter : target.getParameters()) {
            binding.append('|').append(parameter.getType().getName());
            var from = parameter.getAnnotation(FromStep.class);
            if (from != null) binding.append('@').append(from.value().length()).append(':').append(from.value());
        }
        binding.append("->").append(resultType.getName());
        call = new StepSpec.Call(id, handler, retryPolicy(target), null, binding.toString());
        method = AopUtils.selectInvocableMethod(target, bean.getClass());
        ReflectionUtils.makeAccessible(method);

        var parameters = target.getParameters();
        var input = parameters[0].getType();
        arguments.add(ctx -> workflows.decode(ctx.input(), input));
        for (int i = 1; i < parameters.length; i++) {
            arguments.add(bind(parameters[i], outputs));
        }
    }

    private Function<ActivityContext, Object> bind(Parameter parameter, Map<String, Class<?>> outputs) {
        var from = parameter.getAnnotation(FromStep.class);
        if (from == null && parameter.getType() == ActivityContext.class) return ctx -> ctx;
        if (from == null || outputs.get(from.value()) != parameter.getType()) {
            throw new IllegalArgumentException("Expected @FromStep matching an earlier result on " + method);
        }
        return ctx -> workflows.decode(ctx.outputs().get(from.value()), parameter.getType());
    }

    private RetryPolicy retryPolicy(Method target) {
        var retry = target.getAnnotation(Retry.class);
        if (retry == null) return new RetryPolicy(1, Duration.ZERO, Duration.ZERO, protection != null);
        try {
            Duration delay = DurationStyle.detectAndParse(retry.delay());
            Duration cap = retry.maxDelay().isEmpty() ? delay : DurationStyle.detectAndParse(retry.maxDelay());
            return new RetryPolicy(retry.maxAttempts(), delay, cap, protection != null);
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid @Retry on " + target, ex);
        }
    }

    StepSpec.Call call() { return call; }

    @Override
    public String name() { return call.handler(); }

    @Override
    public StepOutcome execute(ActivityContext context) {
        try {
            return new StepOutcome.Success(call.id(), executeOnce(context));
        } catch (JdbcIdempotency.ReceiptSuspendedException ex) {
            return new StepOutcome.Failure(call.id(), ex.getMessage(), StepOutcome.Kind.UNCERTAIN);
        } catch (RetryableStepException ex) {
            // Catch outside the receipt transaction so a retry rolls back any partial writes.
            if (protection != null && protection.mode() == Idempotent.Mode.EXTERNAL && !ex.confirmedRefusal())
                return new StepOutcome.Failure(call.id(), "External outcome unknown", StepOutcome.Kind.RETRYABLE_UNKNOWN);
            return new StepOutcome.Failure(call.id(), "Step requested retry", StepOutcome.Kind.TRANSIENT);
        }
    }

    private Map<String, String> executeOnce(ActivityContext context) {
        if (protection == null) return invoke(context);

        // The task UUID identifies one immutable run step. Attempts and lease generations change.
        return switch (protection.mode()) {
            case JDBC -> receipts.once(context.operationId(), name(), context.input(), db -> invoke(context));
            case EXTERNAL -> receipts.external(context.operationId(), name(), context.input(), () -> invoke(context));
        };
    }

    private Map<String, String> invoke(ActivityContext context) {
        Object[] args = arguments.stream().map(argument -> argument.apply(context)).toArray();
        Object result = ReflectionUtils.invokeMethod(method, bean, args);
        return encodeResult(result);
    }

    @Override
    public Map<String, String> encodeResult(Object value) {
        if (resultType == void.class && value == null) return Map.of();
        if (!resultType.isInstance(value)) throw new IllegalArgumentException("Expected " + resultType.getName());
        return workflows.encode(value, resultType);
    }

    @Override
    public void validateResult(Map<String, String> output) {
        if (resultType == void.class) {
            if (!output.isEmpty()) throw new IllegalArgumentException("Void step cannot have output");
        } else {
            workflows.validateResult(output, resultType);
        }
    }
    
}
