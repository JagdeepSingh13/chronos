# Chronos

**Durable workflows for Spring Boot, backed by PostgreSQL.**

Chronos runs Java methods in order and saves progress between steps. A workflow can wait days for approval, survive an application restart, and resume with the results it already collected. The worker runs inside your Spring application. PostgreSQL holds the queue, timers, and history.

[Get started](docs/README.md) · [Configuration and reliability](docs/reliability.md) · [Architecture](docs/architecture.md)

> **Development snapshot** · `0.1.0-SNAPSHOT` builds from source. Tested with Java 21 and 25, Spring Boot 4.1.1, and PostgreSQL 17. [Replica failover](docs/reliability.md#multiple-replicas-and-failover) is tested with two worker JVMs sharing one PostgreSQL database.

## A workflow that waits for approval

An order needs a price before a manager can approve it. The price must stay the same even if the application restarts or pricing rules change while the order waits.

```java
import dev.chronos.boot.annotation.Await;
import dev.chronos.boot.annotation.FromStep;
import dev.chronos.boot.annotation.Step;
import dev.chronos.boot.annotation.Workflow;

@Workflow(name = "order-approval", version = 1)
public class OrderWorkflow {
    public record Order(String id, int quantity, long unitPriceCents) {}
    public record Quote(long totalCents) {}
    public record Receipt(String orderId, long totalCents) {}

    @Step(order = 1)
    public Quote quote(Order order) {
        return new Quote(Math.multiplyExact(order.quantity(), order.unitPriceCents()));
    }

    @Step(order = 2)
    @Await(id = "approval", signal = "approved", timeout = "2d")
    public Receipt issue(Order order, @FromStep("quote") Quote quote) {
        return new Receipt(order.id(), quote.totalCents());
    }
}
```

Inject `dev.chronos.api.ChronosClient` as `chronos`. Submit the order with a stable business key and return the run ID to the caller.

```java
var order = new OrderWorkflow.Order("O-42", 3, 250);
var runId = chronos.start(OrderWorkflow.class, order.id(), order);
```

The worker saves the quote and releases its execution slot. Later, an authorized approval endpoint delivers a signal using the event ID from the source system.

```java
var disposition = chronos.deliver(runId, "approved", "event-71", java.util.Map.of("by", "Alice"));
```

The worker loads the saved quote and issues the receipt. The worker runs asynchronously. Read the result from a status endpoint or another request.

```java
var receipt = chronos.output(runId, "issue", OrderWorkflow.Receipt.class);
```

The result is empty until the step succeeds. For this order, the stored receipt totals **750 cents**. If approval never arrives, the wait expires after two days and the receipt step is skipped.

## Try it locally

With a JDK, Maven, and Docker Compose installed, run these commands from the repository root.

```sh
./db trace approval
./db stop
```

The [approval integration test](chronos-spring-boot-starter/src/test/java/dev/chronos/LongWorkflowTest.java) restarts Spring while an order waits, delivers the same approval twice, and verifies that shipping runs once. It also cancels a second order and releases its hold. The Compose database retains its data after shutdown.

To use the snapshot in your application, [install the starter and enable the worker](docs/README.md).

## Run multiple workers

Enable `chronos.worker.enabled=true` on each worker instance and point them at the same PostgreSQL database. A free instance can pick up eligible work after another instance loses its lease. See [deployment and recovery](docs/reliability.md#multiple-replicas-and-failover) for timing, version compatibility, and safe replay.

## What survives a failure?

| Event | Behavior |
| --- | --- |
| A caller submits the same order twice | Matching requests with the same workflow name and business key return the same run ID. Conflicting requests fail. |
| The host rolls back a database transaction | Workflow commands roll back with business writes when both use the same writable Spring JDBC transaction. |
| The process stops between steps | A worker resumes from the last committed state. Completed steps keep their saved results. |
| A worker disappears during a step | After the lease expires, Chronos checks replay safety and the remaining attempt budget. Unsafe or exhausted work goes to review. |

A remote service can accept a request before Chronos records the result. **External effects require receiver-side deduplication.** Forward the stable operation ID and verify uncertain outcomes before releasing blocked work.

## Roadmap

The next priority is worker health and operational metrics. Release work also includes performance benchmarks, safe history retention, and published Maven artifacts.

[Build and test Chronos](docs/architecture.md#build-and-verify)
