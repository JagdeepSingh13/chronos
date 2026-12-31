# Follow one run through Chronos

In the examples, `client` is the application’s `ChronosClient` and `driver` is the [ManualDriver](../chronos-core/src/main/java/dev/chronos/api/ManualDriver.java). Spring supplies both through the same engine bean.

**Evaluating an integration?** Read the [Chapter 10 walkthrough](CHAPTER-10.md) for submission, manual execution and operator review.

**Using Chronos in Spring?** Start with [Chapter 6.5](CHAPTER-06-5.md) and run `./db trace annotations`. The rest of this page follows the lower-level engine.

The [class map](chronos-class-map.html) shows how Spring wires Chronos. In the auto-configuration module, `dev.chronos.boot` contains the bean factory and `dev.chronos.boot.annotation` contains the annotations. Follow `boot.workflow` for discovery, [step validation](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/StepValidator.java) and invocation. Follow `boot.worker` for settings and lifecycle.

Open [EngineTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/EngineTest.java) and search for happyPath. This Spring host exercises the starter inside the reactor. The [Chapter 10 consumer](../integration-tests/starter-consumer/pom.xml) separately resolves installed artifacts. The methods read and write are the application's operations. Chronos only knows their names.

```text
client.start(request)    → save a run and schedule A
driver.tick(id)          → A reads "hello" and saves "HELLO"
driver.tick(id)          → B reads A's output and finishes
driver.tick(id)          → empty, there is no more work
```

**Who drives automatic work?** Spring starts [ChronosWorker](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/worker/ChronosWorker.java). Each [TaskWorker](../chronos-engine/src/main/java/dev/chronos/engine/TaskWorker.java) slot calls reserveNext, schedules a heartbeat, then calls execute. Follow [Chapter 7](CHAPTER-07.md) with `./db trace worker`.

## First pass · One tick

In VS Code, use Cmd+P to find a file and Cmd+Shift+O to find a method. Follow these lines in [DefaultChronosClient](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java).

```java
// tick(id)
return store.reserve(runId).map(this::execute);

// tickNext()
return reserveNext().map(this::execute);
```

`map` calls `execute` only when a task was reserved. Both entry points share this method. It calls the handler and saves its result. See [Chapter 6](CHAPTER-06.md) for how the queue picks a run.

| Stop here | What to inspect | Why |
|---|---|---|
| [JdbcWorkflowStore.reserve](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) | A goes from READY to LEASED. The transaction commits before returning. | A second caller cannot take the same ready task. |
| [DefaultChronosClient.invoke](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) | On the first tick the handler is read. On the second it is write and context.outputs contains A’s result. | User code runs outside the claim transaction. |
| [WorkflowRun.apply](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) | Compare the expected step, outcome and attempt. | One matching success advances one position. |
| [JdbcWorkflowStore.commit](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) | saveSnapshot, [TaskLeases.finish](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/TaskLeases.java), event and schedule run together. | A failed insert of B rolls back A's completion. The earlier reservation remains committed. |

## Second pass · Predict the next line

Run `./db trace retry`. Before looking at the last line of each tick, ask whether A actually succeeded.

| After | Current step | Index | Revision | Last event |
|---|---|---:|---:|---|
| Start | A | 0 | 0 | WORKFLOW_STARTED |
| Tick 1 | A | 0 | 2 | RETRY_SCHEDULED |
| Tick 2 | B | 1 | 4 | STEP_SUCCEEDED |
| Tick 3 | None | 2 | 6 | STEP_SUCCEEDED |

The odd revisions are claims. The even revisions after zero record outcomes. The Java-only Chapter 3 exercise skips reservations, so each call to apply changes its revision just once.

Try `./db trace reject` and `./db trace throw`. The first handler reports failure. The second throws before reporting an outcome. Chronos parks the second run in REVIEW because repeating an operation with an unknown effect can be unsafe.

## Third pass · Find any part of the code

Use this table as a lookup when you have a question. The five Maven modules share one JVM.

| Question | Open these files |
|---|---|
| What can my application ask Chronos to do? | [ChronosClient](../chronos-core/src/main/java/dev/chronos/api/ChronosClient.java) provides starts, queries, delivery and cancellation. ManualDriver controls execution. WorkflowOperator handles review. [StartRequest](../chronos-core/src/main/java/dev/chronos/api/StartRequest.java) carries the plan, business key and input. |
| Which version of the plan runs? | [WorkflowKey](../chronos-core/src/main/java/dev/chronos/core/WorkflowKey.java) identifies it. [WorkflowDefinition](../chronos-core/src/main/java/dev/chronos/core/WorkflowDefinition.java) holds its steps. [WorkflowRegistry](../chronos-core/src/main/java/dev/chronos/core/WorkflowRegistry.java) looks it up and checks handler names. |
| What can a step do? | [StepSpec](../chronos-core/src/main/java/dev/chronos/core/StepSpec.java) describes a call or wait. [RetryPolicy](../chronos-core/src/main/java/dev/chronos/core/RetryPolicy.java) sets the attempt limit and delay. |
| How does Spring find a workflow? | [AnnotatedWorkflows](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/AnnotatedWorkflows.java) registers the plan and implements [WorkflowCodec](../chronos-engine/src/main/java/dev/chronos/engine/WorkflowCodec.java). [MethodActivity](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/MethodActivity.java) invokes the bean. |
| Where does my own Java code go? | Add annotated methods as in [OrderWorkflow](../chronos-spring-boot-starter/src/test/java/dev/chronos/orders/OrderWorkflow.java) or implement [Activity](../chronos-core/src/main/java/dev/chronos/api/Activity.java). Read [ActivityContext](../chronos-core/src/main/java/dev/chronos/api/ActivityContext.java). Return [StepOutcome](../chronos-core/src/main/java/dev/chronos/core/StepOutcome.java). |
| Who decides whether to advance? | [WorkflowRun](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) returns a new snapshot with a [WorkflowStatus](../chronos-core/src/main/java/dev/chronos/core/WorkflowStatus.java). |
| Who calls the handler? | [DefaultChronosClient](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) coordinates the step through [WorkflowStore](../chronos-engine/src/main/java/dev/chronos/engine/store/WorkflowStore.java), the engine's storage contract. |
| Who writes SQL? | [JdbcWorkflowStore](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) implements those operations. [ChronosSchema](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/ChronosSchema.java) applies the [migration](../chronos-storage-jdbc/src/main/resources/chronos/migration/V1__workflow_storage.sql). |
| Who creates the objects? | Boot reads the [imports file](../chronos-spring-boot-autoconfigure/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports). [ChronosAutoConfiguration](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/ChronosAutoConfiguration.java) wires registry, store and client. The [starter](../chronos-spring-boot-starter/pom.xml) brings in dependencies. |
| How do I run it? | [db](../db) controls [Compose](../compose.yaml) and runs Maven from the [parent project](../pom.xml). |

### Where to see each guarantee

- [WorkflowRunTest](../chronos-core/src/test/java/dev/chronos/core/WorkflowRunTest.java) checks valid snapshots. [WorkflowTransitionTest](../chronos-core/src/test/java/dev/chronos/core/WorkflowTransitionTest.java) checks ordering. [DomainModelTest](../chronos-core/src/test/java/dev/chronos/core/DomainModelTest.java) checks versions, waiting and retries.
- [ChronosAutoConfigurationTest](../chronos-spring-boot-autoconfigure/src/test/java/dev/chronos/boot/ChronosAutoConfigurationTest.java) checks Spring discovery and overrides.
- [PostgresStoreTest](../chronos-storage-jdbc/src/test/java/dev/chronos/jdbc/PostgresStoreTest.java) checks duplicate starts, stale reports, rollback, waits, large output and persistence.
- [TaskQueueTest](../chronos-storage-jdbc/src/test/java/dev/chronos/jdbc/TaskQueueTest.java) checks competing owners, versions, delayed retries, stale completions and transaction boundaries.
- [WorkflowDiscoveryTest](../chronos-spring-boot-autoconfigure/src/test/java/dev/chronos/boot/workflow/WorkflowDiscoveryTest.java) checks startup errors. [AnnotatedWorkflowTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/AnnotatedWorkflowTest.java) verifies the starter with a real database and a fresh context.
- [EngineTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/EngineTest.java) runs the whole path. Its trace method prints committed events. Set breakpoints in the three methods from the README, then debug this test with PostgreSQL enabled. The terminal trace needs no IDE configuration.

**Three IDs to keep separate.** The business key prevents duplicate submissions. The run ID identifies one execution. The operation ID identifies one task across its attempts. A new claim increments the generation to prevent an old owner from committing.

**Reading check** · If the application disappears just after A returns but before finish commits, PostgreSQL still shows A leased. Chronos has no durable proof of the external effect. See [Chapter 8](CHAPTER-08.md) and [RecoveryTest](../chronos-storage-jdbc/src/test/java/dev/chronos/jdbc/RecoveryTest.java) for the decision to replay or request review.

## Automatic idempotency

Follow [Chapter 8.5](CHAPTER-08-5.md) from [MethodActivity.executeOnce](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/MethodActivity.java) to [JdbcIdempotency](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcIdempotency.java). JDBC runs the method inside the receipt transaction. EXTERNAL runs it before the receipt write. Both return a saved result on replay.

## Module dependencies

Each arrow points from a Maven module to a Chronos dependency declared in its POM. The [README diagram](../README.md#architecture) shows Spring wiring and runtime calls.

```mermaid
flowchart TD
    starter["chronos-spring-boot-starter"] --> boot["chronos-spring-boot-autoconfigure"]
    starter --> jdbc["chronos-storage-jdbc"]
    boot --> jdbc
    boot --> engine["chronos-engine"]
    boot --> core["chronos-core"]
    jdbc --> engine
    engine --> core
```

The engine owns the `WorkflowStore` and `WorkflowCodec` interfaces. Spring injects `JdbcWorkflowStore` and `AnnotatedWorkflows` as their default implementations. This lets the engine call both adapters without importing JDBC or Spring.

### Shared core at runtime

| Caller | Interaction with chronos-core |
| --- | --- |
| `ChronosAutoConfiguration` | Combines annotated and manually supplied `WorkflowDefinition` objects into one `WorkflowRegistry`. |
| `DefaultChronosClient` | Implements `ChronosClient`, indexes `Activity` handlers, calls `runnableKeys()` at construction and `validate()` on start, and converts `WorkflowRun` snapshots to `RunView`. |
| `MethodActivity` | Implements `Activity`, binds arguments from `ActivityContext` and returns a `StepOutcome`. |
| `JdbcWorkflowStore` | Gets core transitively through the engine. Calls `WorkflowRegistry.find()` to restore a plan, `WorkflowRun.apply()` on finish and `leaseExpired()` during recovery. |

The JDBC store commits the claim before the engine invokes the activity. A separate transaction records the outcome and schedules any next step.

## Chapter 9 · Pause, resume and clean up

1. [AnnotatedWorkflows](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/AnnotatedWorkflows.java) places a wait before its method and attaches each compensation to its forward call.
2. [WaitInbox](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/WaitInbox.java) records delivery IDs and decides whether a signal or deadline closes an open wait.
3. [WorkflowRun](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) decides what follows a resume, cancellation or review. [JdbcWorkflowStore](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) saves that decision and schedules the next eligible action.
4. Follow [Chapter 9](CHAPTER-09.md) alongside `./db trace approval`.
