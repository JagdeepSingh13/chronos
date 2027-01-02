# Configuration and reliability

[Chronos](../README.md) · [Using Chronos](README.md) · [Architecture](architecture.md)

[Worker settings](#worker-configuration) · [Failover](#multiple-replicas-and-failover) · [Retries](#retries-and-idempotency) · [Transactions](#transactions) · [Troubleshooting](#troubleshooting) · [Upgrades](#schema-and-upgrades)

## Worker configuration

The default JDBC store needs a PostgreSQL DataSource. Enable the worker only on application instances that should execute tasks.

| Spring property | Default | Behavior |
| --- | --- | --- |
| `chronos.worker.enabled` | `false` | Start background polling with the Spring context. |
| `chronos.worker.concurrency` | `2` | Maximum handlers running concurrently per instance. Minimum 1. |
| `chronos.worker.poll-interval` | `500ms` | Delay after an idle poll. Minimum 1 ms. |
| `chronos.worker.lease-duration` | `5m` | Claim lifetime without renewal, including manual claims. Minimum 3 ms. |
| `chronos.schema.initialize` | `true` | Apply pending migrations on startup. False checks required tables and columns without applying DDL. |

A worker renews active leases every third of the lease duration. Allow database pool capacity for renewals while handlers use JDBC connections. On shutdown, the worker stops polling and allows active attempts 20 seconds to finish before requesting interruption. A method can ignore interruption. The store rejects stale completions.

## Multiple replicas and failover

A replica is another process running your Spring application. Start two or more worker instances against the **same writable PostgreSQL database and Chronos schema**. Deploy compatible workflow definitions and use the following settings on each worker. Submission-only instances can leave polling disabled.

```yaml
chronos:
  worker:
    enabled: true
    concurrency: 2
```

Two instances with two slots each can run up to four methods at once. They share one queue. Each store generates its own owner ID at startup. There is no membership list to maintain.

**Capacity.** Budget for the sum of application connection pools across replicas. Keep spare capacity for heartbeats and claims while local JDBC steps hold connections. Set finite connection and socket timeouts appropriate to your database. The integration suite uses one connection per worker with handlers that release the connection while waiting. Size the production pool for the actual workload.

**Failure and recovery.** With the default five-minute lease, workers try to renew every 100 seconds. After a crash another compatible worker can recover the task once the last lease expires. Add polling time, retry delay, and queue contention to estimate recovery time. Shorter leases increase renewal traffic and the chance of losing ownership during a pause.

| Event | What to expect |
| --- | --- |
| One worker loses database access | Its running Java method may continue. A failed heartbeat is inconclusive. A rejected renewal means the worker must discard its result. |
| The database becomes unavailable to all workers | New claims and durable progress pause. Poll failures trigger randomized backoff. Restore database service before expecting recovery. |
| A lease expires | A compatible worker applies the [replay rules](#retries-and-idempotency). Unsafe work enters review. |
| A worker returns late | PostgreSQL rejects stale completions. A remote call may already have happened, so the receiver must deduplicate it. |

**Rolling deployments.** Bring up instances that support the new version before submitting work to it. Keep at least one instance serving every older version with open runs, including waits and pending corrections. Workers skip unsupported versions and incompatible pinned plans. Allow more than the 20-second drain window for process termination. For schema changes, follow the [upgrade requirements](#schema-and-upgrades).

This covers application worker failure. PostgreSQL availability, replication, and backups remain deployment responsibilities. [Run the replica verification](architecture.md#replica-verification) before changing lease or pool settings.

## Retries and idempotency

Use `@Retry` for bounded retries. Throw `RetryableStepException` for a transient failure. The initial attempt counts toward the limit. An unexpected exception puts the run in `REVIEW` because the handler may have performed an effect.

**Local JDBC writes.** Add `@Idempotent` and use Spring JDBC on the same DataSource and thread. The business write and saved result commit together. A replay can return that result without repeating the write. Independent commits can escape the receipt. See [nested transactions](#nested-transactions).

**Remote calls.** The receiver must deduplicate concurrent and repeated requests with the same operation ID. Pass that ID with every attempt.

```java
@Step(order = 1)
@Retry(maxAttempts = 3, delay = "1s", maxDelay = "30s")
@Idempotent(mode = Idempotent.Mode.EXTERNAL)
public Payment charge(Order order, ActivityContext context) {
    return payments.charge(order, context.operationId().toString());
}
```

A lost response leaves the result uncertain. Use `RetryableStepException.refused(...)` only for a confirmed refusal. A later refusal cannot prove that an earlier request failed. Exhausted attempts with an unknown result require review.

If a worker dies, the next eligible poller checks the expired lease. Replay requires a repeat-safe task, a compatible definition that permits replay, and remaining attempts. Otherwise the run requires review.

## Transactions

An order service records an approval and tells Chronos to ship. If saving the approval fails, shipping must remain blocked. A transaction groups these writes so PostgreSQL commits them together or rolls them back together.

### Use the business transaction

Assume Spring invokes this service through a transactional proxy. Both repositories use Spring JDBC and the same DataSource as Chronos.

```java
@Transactional
public void approve(UUID runId, String eventId, String actor) {
    approvals.recordOnce(runId, eventId, actor);
    var result = chronos.deliver(runId, "approved", eventId, Map.of("by", actor));
    if (result == SignalDisposition.LATE) {
        throw new IllegalStateException("The approval window closed");
    }
}
```

Here the host chooses to reject late approvals. The exception rolls back both the application record and Chronos delivery. A duplicate event must also be safe for the host repository. Use a unique key and reject a changed payload.

[JdbcWorkflowStore.command()](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) selects the transaction before writing.

| Caller | What happens |
|---|---|
| Writable Spring JDBC transaction on the same DataSource | Spring MANDATORY joins it. Run IDs, signal dispositions, cancellation and review changes remain provisional until commit. |
| No active transaction | Chronos opens a short READ COMMITTED transaction and commits before returning. |
| Read-only or unrelated transaction | The write fails. Chronos refuses to silently commit on a separate connection. |

This covers start, startFresh, deliver, cancel, resolve and confirmSuccess. Let exceptions propagate. Catching a failure inside a participating database operation can still leave the transaction marked rollback-only. Validation before a write may fail before participation.

**Lock duration** · Delivery, cancellation, and operator decisions hold run locks until the host transaction ends. Keep transactions short and lock multiple runs in a consistent order. Keep manual ticks outside host transactions. Workers claim, renew, and finish independently.

### Concurrent submissions

PostgreSQL serializes competing inserts for the same workflow name and business key. If the first transaction commits, a matching request gets the original ID. If it rolls back, the waiting transaction can insert its own run. Conflicting payloads fail. The [concurrency test](../integration-tests/starter-consumer/src/test/java/shop/TransactionTest.java) uses READ COMMITTED. At higher isolation or after a deadlock, the host may need to retry the whole transaction.

### Handle a lost commit response

A connection can close before PostgreSQL commits or just after it commits. Both can look like a connection error. Even a failed rollback can mask the first exception.

Retry from a **new transaction** using the same order ID and immutable input.

```java
@Transactional
public UUID place(Order order) {
    orders.insertOrVerify(order);
    return chronos.start(OrderWorkflow.class, order.id(), order);
}
```

The repository must enforce its own unique order ID and verify matching data. Chronos deduplicates the workflow. A fresh random key would allow a second run. Chronos never retries arbitrary host code. Reuse delivery and cancellation IDs too. For an uncertain review commit, inspect history and the blocked revision before deciding again.

[CommitLossTest](../integration-tests/starter-consumer/src/test/java/shop/CommitLossTest.java) closes a real PostgreSQL connection immediately before or after commit and injects a lost response. It verifies both tables before and after replay. This models the two outcomes at the JDBC boundary.

### Nested transactions

A receipt records the result for one logical step. A local JDBC effect and its receipt must commit together for replay to be safe.

| Spring propagation | Inside a JDBC-protected step |
|---|---|
| REQUIRED | A compatible service joins the receipt. Its writes roll back on retry. |
| NESTED | A supporting JDBC manager uses a savepoint. The outer rollback still removes the writes. |
| REQUIRES_NEW | A separate transaction can commit even when the receipt rolls back. The original write may survive. |

[StepValidator](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/StepValidator.java) rejects incompatible settings on the protected method itself. A declared transaction must be writable, unqualified, REQUIRED and use default or READ COMMITTED isolation.

A nested service can still suspend the receipt. [JdbcIdempotency](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcIdempotency.java) observes Spring suspension. If detected when the handler returns or throws, Chronos rolls back the receipt and sends the task to REVIEW, even on a retry request. Verify the independent effect before resolving. Suspension alone is enough to trigger this precaution.

**Limit** · Detection cannot undo an independent commit or protect against a crash before review is saved. Never depend on it for deduplication. Other threads, raw connections, other databases and HTTP effects can escape detection. Use receiver-side deduplication for remote calls. Use an outbox for atomic handoff across databases. Submit inside the active transaction body, outside completion callbacks. The supported contract covers local Spring JDBC, with no distributed transaction guarantee.

[AutomaticIdempotencyTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/boot/AutomaticIdempotencyTest.java) checks that a nested independent ledger entry survives while the receipt rolls back. It also checks that a savepoint write disappears on retry and commits once on success.

## Troubleshooting

Start with `chronos.inspect(runId)` and `chronos.history(runId, -1, 100)`. Check the latest event, current step, and failure reason before taking action.

| Symptom | Check |
| --- | --- |
| ACTIVE with no progress | Verify polling is enabled, the matching definition is deployed, and a retry delay or live lease has elapsed. |
| WAITING after approval | Check signal name, delivery disposition, deadline, and worker availability. |
| CANCELLING or COMPENSATING | Inspect the in-flight step or correction. Cleanup runs one correction at a time. |
| REVIEW | Verify the effect with the receiver before making a decision. |
| Startup fails after an upgrade | Check DataSource selection, schema permissions, migration level, and obsolete properties. |

## Operator review

Restrict `WorkflowOperator` and history access to authorized users. Obtain the operation ID and revision before investigating the receiver's records.

```java
var task = operator.blocked(runId).orElseThrow();
```

If the receiver confirms success, supply the original Java result. Use `null` for a void step.

```java
operator.confirmSuccess(runId, task.revision(), operatorId, evidence, verifiedResult);
```

If a forward operation provably had no effect, use the alternative decision below. It ends forward work and can trigger cleanup.

```java
operator.resolve(runId, new ReviewDecision(task.revision(), operatorId, evidence,
        ReviewDecision.Result.CONFIRMED_NO_EFFECT, Map.of()));
```

A blocked correction requires confirmed completion. If evidence is inconclusive, leave the run blocked. A stale decision fails. Reload the task and history before trying again. Chronos stores operator identity and evidence in history, so use a case reference and exclude secrets.

## Schema and upgrades

The default store uses the `chronos` schema. Flyway may need an additional connection during startup. With externally managed DDL, apply the [versioned SQL migrations](../chronos-storage-jdbc/src/main/resources/chronos/migration) in order before setting `chronos.schema.initialize=false`. Startup checks required tables and columns, not migration checksums in this mode.

- Stop older workers before applying V4. Unfinished tasks with earlier attempts can have uncertain effects.
- Keep matching workflow versions deployed until existing runs finish. Runs created before V3 have only a name and version. Newer runs also pin the plan structure. Method bodies and DTO field changes still require compatibility review.
- Replace obsolete `chronos.worker.migrate=false` or `chronos.schema.mode=validate` with `chronos.schema.initialize=false`. Remove the old heartbeat and shutdown overrides. Unknown fields under the worker and schema prefixes fail startup.
- Preserve deduplication keys, receipts, and signal records through the retry window. Automated retention and purge are [planned](../README.md#roadmap).
