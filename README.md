# Chronos

Chronos is an embedded workflow engine for Spring Boot. It runs ordered Java methods inside your application and persists step results, retry schedules, and execution history in PostgreSQL. After a restart, a worker can resume a run using the saved results of completed steps.

[Architecture](docs/HLD.md) · [Code map](docs/CODE-MAP.md) · [Spring API](docs/CHAPTER-06-5.md) · [Roadmap](docs/ROADMAP.md)

## Integration limits

The [Chapter 10 walkthrough](docs/CHAPTER-10.md) covers the installed starter, transaction boundaries and typed review. Verified with Spring Boot 4.1.1, PostgreSQL 17 and Java 21 and 25.

- **Submission** joins a writable Spring JDBC transaction on the same DataSource. Treat the ID as provisional until commit. A standalone start commits immediately. Other commands still commit independently.
- **External calls** require provider deduplication. A retryable lost reply in EXTERNAL mode enters review when attempts run out. Use `RetryableStepException.refused("Busy")` only for a confirmed refusal.
- **Review** requires host authorization and evidence. Inject `WorkflowOperator` to inspect the blocked operation and supply the original Java result.

## Architecture

![Spring registers plans in chronos-core. The engine validates starts against the registry, invokes activities and calls WorkflowStore. JDBC applies core state transitions and persists results in PostgreSQL.](docs/assets/chronos-architecture.png)

Spring builds a shared `WorkflowRegistry`. The engine uses it to validate starts and select runnable workflows. The JDBC store uses it to restore each run’s definition, then calls `WorkflowRun.apply()` to decide what happens next.

[Module dependencies](docs/CODE-MAP.md#module-dependencies) · [Editable diagram](docs/assets/chronos-architecture.excalidraw)

## Run locally

Requires Java 21 or later, Maven, and Docker with Compose.

```sh
./db trace annotations
```

This starts PostgreSQL and runs an [integration test](chronos-spring-boot-starter/src/test/java/dev/chronos/AnnotatedWorkflowTest.java) that restarts Spring between steps, recovers the first result, and retries the second step.

## Spring Boot setup

Chronos is a development snapshot built with Spring Boot 4.1.1. Run `mvn install` from the repository root, then add the starter to your application.

```xml
<dependency>
    <groupId>dev.chronos</groupId>
    <artifactId>chronos-spring-boot-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

Configure a PostgreSQL `DataSource` and enable the [background worker](docs/CHAPTER-07.md) in `application.yml`.

```yaml
chronos:
  worker:
    enabled: true
```

The default JDBC store applies pending migrations at startup, even with the worker off. If your deployment manages the schema, set `chronos.schema.initialize=false`. Startup then checks the required tables and columns without changing them.

For manual execution, leave the worker disabled (the default) and inject `ManualDriver`. Call `tick(id)` or `tickNext()` outside a transaction. See the [five settings and API changes](docs/CHAPTER-10-5.md) if upgrading a development build.

## Define a workflow

Place the workflow in a package scanned by Spring. Each step receives the original input. `@FromStep` binds a parameter to a saved result.

```java
import dev.chronos.boot.annotation.FromStep;
import dev.chronos.boot.annotation.Step;
import dev.chronos.boot.annotation.Workflow;

@Workflow(name = "receipts", version = 1)
public class ReceiptWorkflow {
    public record Order(String id, int quantity) {}
    public record Quote(int cents) {}
    public record Receipt(String orderId, int totalCents) {}

    @Step(order = 1)
    public Quote quote(Order order) {
        return new Quote(order.quantity() * 250);
    }

    @Step(order = 2)
    public Receipt issue(Order order, @FromStep("quote") Quote quote) {
        return new Receipt(order.id(), quote.cents());
    }
}
```

Inject `dev.chronos.api.ChronosClient` as `chronos`. Use a stable business key for retryable submissions. Use `startFresh(ReceiptWorkflow.class, order)` only when each call should create a new run. The `start` call returns a run ID. The result remains empty until the step succeeds.

```java
var order = new ReceiptWorkflow.Order("O-42", 3);
var id = chronos.start(ReceiptWorkflow.class, order.id(), order);
var receipt = chronos.output(id, "issue", ReceiptWorkflow.Receipt.class);
```

## Execution guarantees

| Scenario | Behavior |
| --- | --- |
| Duplicate submission | Reusing a workflow name and business key returns the existing run ID if the version and input match. Conflicts fail. |
| Transient failure | `RetryableStepException` retries the current step within the `@Retry` limit. The first attempt counts toward that limit. |
| Unexpected exception | The run enters `REVIEW` because the step may already have produced a side effect. |
| Expired lease | Only idempotent steps with attempts remaining can replay. Other runs enter `REVIEW`. |

**External effects require deduplication.** A step can finish its work before Chronos records its success. For remote calls, use `@Idempotent(mode = Idempotent.Mode.EXTERNAL)` and forward `ActivityContext.operationId()` to a receiver that deduplicates requests. For local JDBC writes, `@Idempotent` can commit the write and its receipt in one transaction on the same `DataSource`. See [idempotency and crash recovery](docs/CHAPTER-08-5.md).

## Wait for approval

Put `@Await(id = "approval", signal = "approved", timeout = "2d")` on the shipping step. Chronos releases the worker while the order waits. Your approval endpoint resumes the run with a stable delivery ID.

```java
var disposition = chronos.deliver(runId, "approved", "event-71", Map.of("by", "Alice"));
```

Use `chronos.cancel(runId, "cancel-42")` to stop forward work. A method annotated with `@Compensate("reserve")` can release an earlier hold. [Chapter 9](docs/CHAPTER-09.md) covers deadlines, restart behavior, cleanup and operator review.

**Upgrade** · Stop older workers and apply Flyway through [V4](chronos-storage-jdbc/src/main/resources/chronos/migration/V4__effect_certainty.sql) before polling. Runs created before V3 use name and version only. Keep compatible definitions deployed until those runs finish.

## Development

| Command | Purpose |
| --- | --- |
| `./db trace approval` | Restart during a wait, deduplicate approval and cancel a second order. |
| `mvn install && ./integration-tests/starter-consumer/check.sh` | Verify the installed starter, transaction guarantees, review, lost replies, metadata and schema upgrades on disposable databases. |
| `mvn test` | Run tests that require no database. |
| `./db verify` | Run the full build with PostgreSQL integration tests. |
| `./db stop` | Stop PostgreSQL and retain its data. |
