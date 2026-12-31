# Chapter 10 · Integrating Chronos into a Spring Boot service

**Goal** · An order service should be able to save an order and start its workflow safely. We tested the packaged starter from a separate Maven project. [The original audit](CHAPTER-10-AUDIT.md) records what failed before these changes.

## 10b · Three correctness fixes

### 1. Commit the order and workflow together

Inject [ChronosClient](../chronos-core/src/main/java/dev/chronos/api/ChronosClient.java) into the application service. Assume both repositories use the same Spring JDBC DataSource.

```java
@Transactional
public UUID place(Order order) {
    orders.insert(order);
    return workflows.start(OrderWorkflow.class, order.id(), order);
}
```

Previously, Chronos opened a separate transaction. Rolling back the order left a runnable workflow. Now [JdbcWorkflowStore.start](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) checks whether Spring already has a transaction.

```text
Host starts a transaction
    insert order
    start workflow → insert run, first event and task or wait
    ├─ rollback → all these writes disappear
    └─ commit   → a worker can now see the task
```

With an active transaction, Spring's MANDATORY policy requires a compatible transaction on the same DataSource. A read-only transaction or a transaction on another source fails. Treat the UUID as provisional until the host commits. Outside a transaction, Chronos commits the start itself.

Only submission joins the host. Signals, cancellation, review, claims, heartbeats and completion still use independent transactions. Submit follow-up commands after commit. Keep manual ticks outside host transactions.

### 2. Remember a lost reply

A provider accepts a charge, then its reply disappears. The provider key makes it safe to ask again. The charge may already exist.

| What the handler knows | How to report it | When attempts run out |
|---|---|---|
| External request may have succeeded, safe to repeat with the same key | Throw `new RetryableStepException("No reply")` in EXTERNAL mode | REVIEW before any cleanup |
| Provider confirmed this attempt had no effect | Throw `RetryableStepException.refused("Busy")` | Failure policy if all attempts were confirmed safe |
| Result is unknown and replay is unsafe | Surface an unexpected runtime exception | REVIEW immediately |

[MethodActivity](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/MethodActivity.java) classifies the attempt. [V4](../chronos-storage-jdbc/src/main/resources/chronos/migration/V4__effect_certainty.sql) stores `effect_unknown` on the task. A lost lease also sets it. A later refusal cannot clear a prior unknown effect. A successful replay or verified operator decision can. Ordinary JDBC retries still roll back the local effect and receipt together.

### 3. Validate an operator's result

An operator previously could confirm a successful reservation without its required result. Shipping then failed while reading that value. Now use [WorkflowOperator](../chronos-core/src/main/java/dev/chronos/api/WorkflowOperator.java) after authorizing the operator and checking the receiver's evidence.

```java
var task = operator.blocked(runId).orElseThrow();
operator.confirmSuccess(runId, task.revision(), actor, "Provider case 47", reservation);
```

Pass the original Java return type, or `null` for void. The method binding validates and serializes the result before the write. The store locks the run and checks its revision, operation ID, direction and step again. A bad result or stale decision leaves the blocked task and history intact. The existing map-based `resolve` also validates annotated results. Manual map activities keep their own output contract.

For confirmed absence use `resolve` with `CONFIRMED_NO_EFFECT` and an empty output map. A blocked correction requires confirmed completion. Check `task.direction()` and `task.originalFailure()` when investigating cleanup.

## 10c · Choose the smallest interface

| Inject | Job |
|---|---|
| `ChronosClient` | Keyed `start`, deliberate `startFresh`, `inspect`, `history`, `output`, `deliver` and `cancel` |
| `ManualDriver` | Run one method with `tick` or `tickNext` when driving work yourself |
| `WorkflowOperator` | Inspect and reconcile blocked effects |

The default starter exposes one implementation through these interfaces. The split helps limit accidental use. The host still controls access, including access to review evidence in history.

```java
var result = workflows.deliver(runId, "approved", "event-71", Map.of("by", actor));
```

A matching open wait returns CONSUMED. A future wait returns BUFFERED, including during forward review. A repeated delivery ID with identical content returns DUPLICATE. Conflicting content fails. An ineligible or expired delivery returns LATE. An approval buffered during review cannot release a blocked task. It is consumed when the verified decision reaches the wait.

## 10d · Configure the installed starter

The baseline is Java 21, Spring Boot 4.1.1 and PostgreSQL. Use one DataSource or mark the Chronos source `@Primary`. The configuration processor packages IDE hints and defaults.

The default JDBC store applies pending migrations at startup. Set `chronos.schema.initialize=false` if the host prepares the schema. Chronos then checks required tables and columns before serving requests. Both paths work with manual execution and background workers.

The worker stays opt-in and uses the default engine. Disable polling with a custom client. Custom stores own their schema and implement the [store contract](../chronos-engine/src/main/java/dev/chronos/engine/store/WorkflowStore.java). [Chapter 10.5](CHAPTER-10-5.md) explains the simplification and lists the changes for existing applications.

**Upgrade** · Stop older workers before applying V4. Earlier attempts on unfinished tasks are conservatively marked uncertain. Keep compatible workflow versions deployed. Type names in a plan cannot detect every DTO field change. Preserve the JSON envelope and publish a new workflow version for incompatible changes.

## Verify it

```sh
./db verify
mvn install
./integration-tests/starter-consumer/check.sh
```

The [consumer](../integration-tests/starter-consumer/src/test/java/shop/StarterConsumerTest.java) uses installed JARs and disposable PostgreSQL. It checks a second connection before commit, rollback, refused and lost responses, review validation, metadata and restart. [SchemaTest](../integration-tests/starter-consumer/src/test/java/shop/SchemaTest.java) runs each V1, V2 and V3 upgrade independently. The payment receiver is simulated. Restart checks reopen Spring in one JVM.

[Previous · Long-running workflows](CHAPTER-09.md) · [Architecture](HLD.md) · [Roadmap](ROADMAP.md)
