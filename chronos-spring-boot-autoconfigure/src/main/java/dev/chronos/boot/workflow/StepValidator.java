package dev.chronos.boot.workflow;

import dev.chronos.api.ActivityContext;
import dev.chronos.boot.annotation.FromStep;
import dev.chronos.boot.annotation.Idempotent;
import dev.chronos.jdbc.JdbcIdempotency;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Future;
import org.springframework.aop.support.AopUtils;
import org.springframework.core.ReactiveAdapterRegistry;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;

/** Check step signatures and transaction requirements once during discovery. */
final class StepValidator {
    private StepValidator() {}

    static void validate(Object bean, Method target, Idempotent protection, JdbcIdempotency receipts) {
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
        if (protection != null) validateProtection(bean, target, protection, receipts);
    }

    private static void validateProtection(Object bean, Method target, Idempotent protection, JdbcIdempotency receipts) {
        if (receipts == null) {
            throw new IllegalArgumentException("@Idempotent requires a DataSource or JdbcIdempotency bean on " + target);
        }
        var tx = new AnnotationTransactionAttributeSource().getTransactionAttribute(target, AopUtils.getTargetClass(bean));
        if (protection.mode() == Idempotent.Mode.EXTERNAL) {
            if (tx != null) throw new IllegalArgumentException("Remove @Transactional from EXTERNAL step " + target);
            if (!Arrays.asList(target.getParameterTypes()).contains(ActivityContext.class)) {
                throw new IllegalArgumentException("EXTERNAL requires ActivityContext for the operation ID on " + target);
            }
            return;
        }
        if (tx != null && (tx.getPropagationBehavior() != TransactionDefinition.PROPAGATION_REQUIRED
                || (tx.getIsolationLevel() != TransactionDefinition.ISOLATION_DEFAULT
                    && tx.getIsolationLevel() != TransactionDefinition.ISOLATION_READ_COMMITTED)
                || tx.isReadOnly() || (tx.getQualifier() != null && !tx.getQualifier().isBlank()))) {
            throw new IllegalArgumentException("Use the default writable REQUIRED transaction for @Idempotent on " + target);
        }
    }

    private static boolean concrete(Class<?> type) {
        return !type.isPrimitive() && !Modifier.isAbstract(type.getModifiers())
                && type != Object.class && type.getTypeParameters().length == 0;
    }
}
