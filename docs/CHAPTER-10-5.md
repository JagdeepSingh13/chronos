# Chapter 10.5 · Simplifying Chronos before release

An order service needs to submit work, know what happened and sometimes send an approval. It should be able to do that without understanding worker threads or database locks.

## 1 · Follow one order

With a configured PostgreSQL DataSource, enable background execution in the host.

```yaml
chronos:
  worker:
    enabled: true
```

Inject [ChronosClient](../chronos-core/src/main/java/dev/chronos/api/ChronosClient.java) into the order service.

```java
var id = chronos.start(OrderWorkflow.class, order.id(), order);
```

1. At startup [ChronosAutoConfiguration](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/ChronosAutoConfiguration.java) prepares the schema, creates the JDBC store and connects the engine to the registered methods.
2. The service supplies the order ID as the business key. A duplicate request with matching version and input gets the same run ID. If the service rolls back a shared JDBC transaction, the run rolls back with it.
3. A free worker claims a due step, commits the claim and invokes the Java method. The service can read progress with `chronos.inspect(id)`. It never has to count steps or call `tick`.

For manual execution, leave polling off and inject [ManualDriver](../chronos-core/src/main/java/dev/chronos/api/ManualDriver.java). Call `driver.tick(id)` for one run or `driver.tickNext()` for any supported run. For a blocked effect, an authorized service uses [WorkflowOperator](../chronos-core/src/main/java/dev/chronos/api/WorkflowOperator.java) after checking the receiver. These three interfaces share one engine bean.

## 2 · Choose who prepares the database

A service may only submit orders while a separate instance runs the worker. Both need a usable schema. That is why startup handles schema preparation independently of polling.

| Setting | Default | What it controls |
|---|---|---|
| `chronos.schema.initialize` | `true` | Apply pending Chronos migrations. Set false to check required tables and columns without DDL. |
| `chronos.worker.enabled` | `false` | Start background execution. |
| `chronos.worker.concurrency` | `2` | Maximum concurrent handlers per instance. |
| `chronos.worker.poll-interval` | `500ms` | Delay after finding no work. |
| `chronos.worker.lease-duration` | `5m` | How long a task claim lasts without renewal. |

If a deployment job owns migrations, run it first and set `chronos.schema.initialize=false`. An outdated schema then stops startup. Custom stores manage their own schema.

## 3 · Keep the safety checks together

A worker that claims a task for five minutes tries to renew it every 100 seconds. [WorkerProperties](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/worker/WorkerProperties.java) derives that interval by dividing the lease by three. Shutdown gives active handlers 20 seconds to finish before requesting interruption.

Suppose worker A stops responding and B eventually reclaims its task. A wakes up and tries to save a result. [TaskLeases](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/TaskLeases.java) checks the owner, generation, attempt and deadline. The stale update fails. [JdbcWorkflowStore](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) rolls back the whole completion transaction. This protects stored progress. External effects still need the [idempotency and review rules](CHAPTER-10.md).

[WorkflowRun](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) checks each status against the current step. The store now loads earlier outputs and received signals in one query. A method still receives the same values through `@FromStep`.

## 4 · Update a previous development build

| Previous usage | Current usage |
|---|---|
| `WorkflowClient` | Inject `ChronosClient`. |
| `start(Type.class, input)` | Use `startFresh(Type.class, input)` for a distinct run every time. Keep keyed starts unchanged. |
| `client.signal(...)` | Call `client.deliver(...)` and use its delivery status. |
| `client.tick(...)` or `client.tickNext()` | Use `ManualDriver`. |
| `client.resolve(...)` | Use `WorkflowOperator`. For typed success use `confirmSuccess`. |
| `WorkerExecution` | The built-in worker calls the default engine directly. Disable it with a custom client. |
| `schema.mode=validate` or `worker.migrate=false` under `chronos` | Set `chronos.schema.initialize=false`. |
| Other schema modes and worker migration flags | Remove them. Manual hosts now migrate by default too. |
| `worker.heartbeat-interval` or `worker.shutdown-grace` under `chronos` | Remove both. Timing follows the rules above. |

Unknown fields under `chronos.worker` and `chronos.schema` fail startup so an obsolete opt-out cannot silently change schema ownership. The V1–V4 SQL files are unchanged.

[Run the independent consumer](CHAPTER-10.md#verify-it) to check the packaged starter, schema upgrades, rollback, restart and operator review.
