package dev.chronos.boot;

import dev.chronos.api.*;
import dev.chronos.core.*;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Future;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import org.springframework.aop.support.AopUtils;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.ReactiveAdapterRegistry;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Async;
import org.springframework.util.ReflectionUtils;

/** Bind arguments once, then invoke the actual Spring bean for each attempt. */
final class MethodActivity implements Activity {
    private final Object bean;
    private final Method method;
    private final StepSpec.Call call;
    private final Class<?> resultType;
    private final AnnotatedWorkflows workflows;
    private final List<Function<ActivityContext, Object>> arguments = new ArrayList<>();

    MethodActivity(Object bean, Method target, WorkflowKey key, Map<String, Class<?>> outputs,
                   AnnotatedWorkflows workflows) {
        this.bean = bean;
        this.workflows = workflows;
        validate(target);
        resultType = target.getReturnType();
        var step = target.getAnnotation(Step.class);
        String id = step.id().isEmpty() ? target.getName() : step.id();
        if (outputs.containsKey(id)) throw new IllegalArgumentException("Duplicate step id on " + target);
        // Qualify local ids by plan. The name length keeps names containing ':' unambiguous.
        String handler = "spring:" + key.name().length() + ":" + key.name() + ":" + key.version() + ":" + id;
        call = new StepSpec.Call(id, handler, retryPolicy(target));
        method = AopUtils.selectInvocableMethod(target, bean.getClass());
        ReflectionUtils.makeAccessible(method);

        var parameters = target.getParameters();
        var input = parameters[0].getType();
        arguments.add(ctx -> workflows.decode(ctx.input(), input));
        for (int i = 1; i < parameters.length; i++) {
            arguments.add(bind(parameters[i], outputs));
        }
    }

    private void validate(Method target) {
        int modifiers = target.getModifiers();
        if (!Modifier.isPublic(modifiers) || Modifier.isStatic(modifiers) ||
                (Modifier.isFinal(modifiers) && AopUtils.isCglibProxy(bean))) {
            throw new IllegalArgumentException("Expected a public, invocable instance method: " + target);
        }
        if (target.getParameterCount() == 0 || target.getParameters()[0].isAnnotationPresent(FromStep.class)
                || !concrete(target.getParameterTypes()[0]) || target.getParameterTypes()[0] == ActivityContext.class) {
            throw new IllegalArgumentException("First parameter must be a concrete workflow input on " + target);
        }
        var result = target.getReturnType();
        if (AnnotatedElementUtils.hasAnnotation(target, Async.class)
                || AnnotatedElementUtils.hasAnnotation(AopUtils.getTargetClass(bean), Async.class)
                || Future.class.isAssignableFrom(result) || CompletionStage.class.isAssignableFrom(result)
                || ReactiveAdapterRegistry.getSharedInstance().getAdapter(result) != null
                || (result != void.class && !concrete(result))) {
            throw new IllegalArgumentException("Expected a synchronous concrete result or void on " + target);
        }
    }

    private boolean concrete(Class<?> type) {
        return !type.isPrimitive() && !Modifier.isAbstract(type.getModifiers())
                && type != Object.class && type.getTypeParameters().length == 0;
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
        if (retry == null) return RetryPolicy.ONCE;
        try {
            Duration delay = DurationStyle.detectAndParse(retry.delay());
            Duration cap = retry.maxDelay().isEmpty() ? delay : DurationStyle.detectAndParse(retry.maxDelay());
            return new RetryPolicy(retry.maxAttempts(), delay, cap, retry.idempotent());
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("Invalid @Retry on " + target, ex);
        }
    }

    StepSpec.Call call() { return call; }

    @Override
    public String name() { return call.handler(); }

    @Override
    public StepOutcome execute(ActivityContext context) {
        Object[] args = arguments.stream().map(argument -> argument.apply(context)).toArray();
        Object result;
        try {
            result = ReflectionUtils.invokeMethod(method, bean, args);
        } catch (RetryableStepException ex) {
            return new StepOutcome.Failure(call.id(), "Step requested retry", StepOutcome.Kind.TRANSIENT);
        }
        if (resultType == void.class) return new StepOutcome.Success(call.id());
        return new StepOutcome.Success(call.id(), workflows.encode(result, resultType));
    }
}
