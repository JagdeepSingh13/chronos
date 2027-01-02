# Using Chronos

[Chronos](../README.md) · [Configuration and reliability](reliability.md) · [Architecture](architecture.md)

This guide adds Chronos to an existing Spring Boot application and runs the [order approval workflow](../README.md#a-workflow-that-waits-for-approval). Use Java 21 or 25, Spring Boot 4.1.1, Maven, and PostgreSQL 17 for the tested setup.

## Install the snapshot

From the Chronos checkout, install the artifacts in your local Maven repository.

```sh
mvn install
```

Add the starter to your application's `pom.xml`. It includes Spring JDBC, the PostgreSQL driver, and Chronos auto-configuration.

```xml
<dependency>
    <groupId>dev.chronos</groupId>
    <artifactId>chronos-spring-boot-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

## Connect the database

If your application already has a PostgreSQL DataSource, keep it. For multiple sources, mark the one Chronos should use as `@Primary`. To use the repository's development database, run the following in the shell that will launch your application.

```sh
./db up
export CHRONOS_DB_PASSWORD="$(cat .chronos-password)"
```

Use these settings in the application's `application.yml`. Omit the `spring.datasource` section when using an existing source.

```yaml
spring:
  datasource:
    url: jdbc:postgresql://127.0.0.1:55432/chronos
    username: chronos
    password: ${CHRONOS_DB_PASSWORD}

chronos:
  worker:
    enabled: true
```

By default, the starter runs Flyway migrations in the `chronos` schema at startup, even with polling disabled. If a deployment job owns DDL, [prepare the schema separately](reliability.md#schema-and-upgrades) before starting the application.

## Register the workflow

Copy [OrderWorkflow.java from the README](../README.md#a-workflow-that-waits-for-approval) into a package scanned by Spring. Add your package declaration above the imports. The `@Workflow` annotation registers a Spring component. For the service below, place both files in the same package.

```java
import dev.chronos.api.ChronosClient;
import dev.chronos.api.SignalDisposition;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class OrderService {
    private final ChronosClient chronos;

    public OrderService(ChronosClient chronos) {
        this.chronos = chronos;
    }

    public UUID submit(OrderWorkflow.Order order) {
        return chronos.start(OrderWorkflow.class, order.id(), order);
    }

    public SignalDisposition approve(UUID runId, String eventId, String actor) {
        return chronos.deliver(runId, "approved", eventId, Map.of("by", actor));
    }

    public Optional<OrderWorkflow.Receipt> receipt(UUID runId) {
        return chronos.output(runId, "issue", OrderWorkflow.Receipt.class);
    }
}
```

## Verify the run

1. Call `submit(new OrderWorkflow.Order("O-42", 3, 250))` and retain the UUID. Use a new order ID for each new run.
2. Read `chronos.inspect(runId)` until the status reaches `WAITING`. Restart the application if you want to verify persistence.
3. After authorizing the caller, invoke `approve(runId, "event-71", "Alice")`. A matching open wait returns `CONSUMED`. An early approval can return `BUFFERED`.
4. Once the status reaches `COMPLETED`, `receipt(runId)` contains the order ID and 750 cents.

A run that stays `ACTIVE` may have no worker polling for its version. Check [worker settings and diagnostics](reliability.md). A non-web application that would otherwise exit can set `spring.main.keep-alive=true`.

For more than one application instance, follow [multiple replicas and failover](reliability.md#multiple-replicas-and-failover).

## Workflow API

Use annotations from `dev.chronos.boot.annotation` and client interfaces from `dev.chronos.api`.

| Annotation | Contract |
| --- | --- |
| `@Workflow(name = "orders", version = 1)` | Registers a Spring component. Each name and version identifies one definition. |
| `@Step(order = 1, id = "quote")` | Runs a public, synchronous instance method. Orders must be positive and unique. The ID defaults to the method name. |
| `@FromStep("quote")` | Supplies an earlier step's saved output. The parameter type must match the return type. |
| `@Await(id = "approval", signal = "approved", timeout = "2d")` | Pauses before the annotated step. Omit the signal to create a timer. |
| `@Retry(maxAttempts = 3, delay = "1s", maxDelay = "30s")` | Allows three total attempts with capped backoff and jitter. |
| `@Idempotent` | Protects local JDBC writes with a receipt. See [external calls](reliability.md#retries-and-idempotency) for remote effects. |
| `@Compensate("reserve")` | Registers a corrective method for a successful reservation. |

Every step takes the same concrete workflow input as its first parameter. Use a concrete result type or `void`. Additional parameters can read earlier results or receive an `ActivityContext`. Keep workflow beans stateless because concurrent runs share the same Spring bean.

Choose stable step IDs and keep input and output JSON compatible for the lifetime of the run. Store large documents separately and pass references. The JDBC store limits encoded input, step output, signal payloads, and review evidence to 64 KiB each.

## Submit and inspect

```java
var runId = chronos.start(OrderWorkflow.class, order.id(), order);
var snapshot = chronos.inspect(runId);
var events = chronos.history(runId, -1, 50);
var quote = chronos.output(runId, "quote", OrderWorkflow.Quote.class);
```

- `start` deduplicates by workflow name and business key. The version, input, and any stored plan must match. Use `startFresh(OrderWorkflow.class, order)` when each call should create a distinct run.
- `inspect` returns an optional snapshot with status, revision, current step, and failure reason. An empty result means the run was not found.
- `history` returns events in sequence order. Pass the last sequence as the next cursor. The page size is 1–1,000.
- `output` returns an optional successful forward result. A void step has no result. Check the snapshot to distinguish pending work from failure.

## Signals and deadlines

Deliver an event with a stable ID, using the same payload on retries.

```java
var result = chronos.deliver(runId, "approved", eventId, Map.of("by", actor));
```

| Disposition | Meaning |
| --- | --- |
| `CONSUMED` | The signal matched an open wait. A worker can claim the next step. |
| `BUFFERED` | The run can reach this wait later. Delivery during review cannot clear the review. |
| `DUPLICATE` | The same delivery ID and content already exist for this run. Changed content is rejected. |
| `LATE` | The signal can no longer resume the run. |

Read a consumed payload from `context.outputs().get("approval")` using the wait ID. A signal timeout fails the wait by default. Set `continueOnTimeout = true` to proceed without a signal and handle a missing payload. Timers and waits release the worker slot.

## Cancellation and cleanup

Call `chronos.cancel(runId, requestId)` with a stable cancellation ID. A running method may finish before cancellation takes effect. Chronos schedules eligible compensations in reverse order after the effect is known. An uncertain effect requires [operator review](reliability.md#operator-review).

For example, a reservation step can return a hold ID. If the order is cancelled, the correction can use that ID to release the hold.

```java
@Compensate("reserve")
public void release(Order order, @FromStep("reserve") String holdId) {
    inventory.release(holdId);
}
```

The application defines what a valid correction means. Cancellation cannot reverse an external charge on its own.

## Manual execution

Leave the worker disabled and inject `ManualDriver` to control execution in tests or a host scheduler. Call `driver.tick(runId)` for a specific run or `driver.tickNext()` for any supported run. Call both outside a host transaction. Each poll invokes at most one handler. An empty result can still mean that a timer or recovery decision advanced.

Manual execution does not renew leases. Choose a lease longer than the expected handler duration or use the background worker.
