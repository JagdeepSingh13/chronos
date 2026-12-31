# Chapter 7 · Who calls the next step?

In Chapter 6.5 we could write a Spring workflow and save a quote. But the caller still had to know how many steps to run and when to retry. A controller that submits an order should be able to return its run ID and get on with the next request.

We built a **worker**. It lives inside the Spring application, asks PostgreSQL for ready tasks and executes them in the background.

## 1 · Turn it on

Add this to the host application's `application.yml`.

```yaml
chronos:
  worker:
    enabled: true
    concurrency: 2
```

With the starter, a PostgreSQL DataSource and the [Chapter 6.5 workflow](../chronos-spring-boot-starter/src/test/java/dev/chronos/orders/OrderWorkflow.java) in place, the caller now needs one line.

```java
var id = chronos.start(OrderWorkflow.class, order.id(), order);
```

The ID tells us the run was saved. Completion comes later. Use `chronos.inspect(id)` to check progress and `chronos.output(id, "issue", Receipt.class)` to read the receipt once it exists.

[ChronosAutoConfiguration](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/ChronosAutoConfiguration.java) creates the worker when enabled with the default client. [ChronosWorker](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/worker/ChronosWorker.java) implements Spring’s `SmartLifecycle`. Spring calls `start()` when the context starts and `stop()` when it closes. In a standalone application that otherwise exits, keep the process alive with `spring.main.keep-alive=true`.

## 2 · What does a worker actually do?

Open [TaskWorker.poll](../chronos-engine/src/main/java/dev/chronos/engine/TaskWorker.java). A **slot** is one loop that can run one handler at a time. We start two by default.

```java
var task = client.reserveNext();
if (task.isPresent()) {
    run(task.get());
    continue;
}
```

A free slot uses Chapter 6’s queue selection. If it gets a task, it runs it on that slot and immediately looks for more. An empty poll or database error causes a short wait. This avoids constantly querying an idle or unavailable database.

Imagine three orders arrive together.

```text
Slot 1       Order A ── calculating price ── save result
Slot 2       Order B ── calculating price ── save result
PostgreSQL   Order C ── READY until a slot asks for work
```

Why leave C in PostgreSQL? Claiming it early would start its lease while both slots were busy. Limiting how much work we take is called **backpressure**. Different orders can run concurrently. Each order still follows its own step sequence.

## 3 · What if a step takes longer than its lease?

A lease gives a worker permission to finish a task until a deadline. A **heartbeat** is a short database update that extends that deadline while the task runs.

`TaskWorker.run` schedules heartbeats separately so a busy handler cannot occupy the thread needed to renew its own lease. It then calls the same [client.execute](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) used by manual ticks. A `finally` block cancels the heartbeat when execution ends.

[TaskLeases.renew](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/TaskLeases.java) checks the task, owner, generation, attempt and deadline. Only a matching live lease can move forward. A heartbeat changes neither the run revision nor the event history. If ownership changes, the old worker cannot renew or commit. A temporary database error leaves the next heartbeat free to try again.

Chronos releases its claim transaction before calling Java. A step using its own `@Transactional` may still use a connection. Leave enough pool capacity for application requests, renewals and result writes.

## 4 · What happens when Spring stops?

1. Wake idle loops and stop polling. A claim already underway may still return work.
2. Keep renewing active tasks while they finish within the grace period.
3. At the deadline, interrupt the slots and stop renewals. The worker checks for forced shutdown before calling the handler and before starting the result write.

An interrupt is a request. It cannot undo an external call or force an uncooperative handler to exit. A crash can leave a task leased. Deciding when it is safe to repeat that work belongs to [Chapter 8](CHAPTER-08.md).

## 5 · Watch it happen

Run `./db trace worker` from the repository root. [WorkerTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/WorkerTest.java) holds two handlers open and gives the worker just one database connection.

| Observation | What it proves |
|---|---|
| A lease moves forward while both handlers are busy. | The handlers released the connection and the heartbeat can use it. |
| The third run stays at revision zero. | The worker has taken only as many tasks as it can run. |
| We stop the worker and release the first two handlers. | Both finish while the third remains queued. |
| We restart the worker. The third task reports busy once and then succeeds. | The same queue handles new work and scheduled retries without manual ticks. |

This is a graceful restart within one Spring context. [AnnotatedWorkflowTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/AnnotatedWorkflowTest.java) separately checks that the full quote and receipt workflow completes automatically.

## Configuration reference

All settings use the `chronos.worker` prefix. See [WorkerProperties](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/worker/WorkerProperties.java).

| Setting | Default | Why |
|---|---|---|
| `enabled` | `false` | Existing applications retain manual control. |
| `concurrency` | `2` | Maximum simultaneous background handlers per worker. Manual ticks run separately. |
| `poll-interval` | `500ms` | Pause after an empty or failed poll. |
| `lease-duration` | `5m` | Lifetime of a JDBC claim, including manual claims. Only worker claims get heartbeats. |

The worker renews every third of the lease. With a five-minute lease it tries after 100 seconds, leaving time to recover from a missed renewal. Set a lease of at least 3 ms so the interval is at least 1 ms. On shutdown the worker gives active attempts 20 seconds to finish before requesting interruption.

The default JDBC store runs Flyway at startup, which may require an extra connection. To manage migrations separately, apply them before startup and set `chronos.schema.initialize=false`. Chronos checks schema readiness even in manual mode.

[Previous · Spring annotations](CHAPTER-06-5.md) · [Code map](CODE-MAP.md) · [Roadmap](ROADMAP.md)
