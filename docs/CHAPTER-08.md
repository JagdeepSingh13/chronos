# Chapter 8 · Did the receipt already get issued?

In Chapter 7 the worker kept its lease alive while a step ran. What if the JVM disappears halfway through step B?

```text
A   Calculate the price        saved
B   Issue the receipt          receiver committed receipt R42
    Worker crashes             Chronos still sees B as LEASED
C   Notify the customer        waiting for B's result
```

The next worker knows when B’s lease expires. It cannot tell whether the first worker stopped before issuing the receipt or immediately after. We need a way to ask for B again without issuing a second receipt.

## 1 · Start with the crash

Run `./db trace recovery` from the project root with Docker running. [RecoveryTest.crash](../chronos-storage-jdbc/src/test/java/dev/chronos/jdbc/RecoveryTest.java) starts a child JVM, waits for its independent PostgreSQL write, then kills that child before Chronos can save the result.

The test first checks that a replacement cannot take a live lease. It then moves the test deadline to the present to avoid waiting five minutes. [WorkerTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/WorkerTest.java) separately lets a one-second lease expire naturally.

| What changed? | First attempt | Replacement |
|---|---|---|
| Step | B | B |
| Operation ID | Same task UUID | Same task UUID |
| Generation | 1 | 2 |
| Receiver result | Creates R42 | Returns R42 |
| Receipts created in total | 1 | 1 |

**Idempotency** means repeating the same request leaves the same business result. Generation protects Chronos from a late worker. The operation ID lets the receiver recognize a repeat. The business key passed to `start` solves a third problem, duplicate workflow submissions.

## 2 · Tell Chronos which steps can repeat

Here is how a Spring method would call a receipt service that accepts an idempotency key. The service must store and honor that key, even for overlapping requests.

```java
@Step(order = 2)
@Retry(maxAttempts = 4, delay = "1s", maxDelay = "4s")
@Idempotent(mode = Idempotent.Mode.EXTERNAL)
public Receipt issue(Order order, @FromStep("quote") Quote quote, ActivityContext ctx) {
    return receipts.issue(ctx.operationId(), order.id(), quote.cents());
}
```

Do not use the attempt number or generate a new UUID on each call. Omit `@Idempotent` if you cannot guarantee safe replay. The annotation declares a guarantee your code or service provides.

## 3 · Decide whether to retry

[WorkflowRun.leaseExpired](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) applies the recovery rule. [JdbcWorkflowStore.recoverExpired](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) runs under the run lock, asks [TaskLeases.lockExpired](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/TaskLeases.java) to recheck expiry under the task lock and saves the decision with its history event.

| Evidence | Attempts left | Budget exhausted |
|---|---|---|
| Confirmed refusal with no prior uncertainty | Schedule retry | Failure policy |
| Retryable lost reply in EXTERNAL mode | Schedule retry | REVIEW under [Chapter 10](CHAPTER-10.md) |
| Lease expired and replay is safe | Schedule retry | REVIEW |
| Lease expired and replay safety is unknown | REVIEW | REVIEW |
| Unexpected runtime exception | REVIEW | REVIEW |

Why REVIEW on the last crash? The last attempt may already have succeeded. A person needs to reconcile the receiver’s records before deciding what happened. [Chapter 9](CHAPTER-09.md) adds an audited decision after operator reconciliation.

The worker, `tick(id)` and `tickNext()` all use this path. A poll can record `LEASE_REVIEW` or `LEASE_RETRY_SCHEDULED` and return empty because no Java handler ran. Read `inspect` and `history` to see the decision.

## 4 · Spread retries over time

[RetryPolicy.delayMillis](../chronos-core/src/main/java/dev/chronos/core/RetryPolicy.java) counts the first attempt toward the limit. For the annotation above, the first retry waits 1 second. Later retries wait 1–2 seconds and 2–4 seconds. The random variation is called **jitter**. It helps keep workers from retrying at the same instant.

Omit `maxDelay` for a fixed delay. Chronos samples the delay once and stores the next eligible time in PostgreSQL. Restarting during that wait preserves the deadline. A crash and an explicit retry consume the same budget.

## 5 · Make a PostgreSQL write repeatable

If your service owns the database change, [JdbcIdempotency.once](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcIdempotency.java) can implement the receiving side. The starter supplies this helper for a single or primary DataSource. [Chapter 8.5](CHAPTER-08-5.md) automates this callback for Spring steps. This example assumes an application-owned `receipts` table.

```java
return receiver.once(ctx.operationId(), "issue",
        Map.of("order", order.id(), "cents", Integer.toString(quote.cents())), db -> {
    var receipt = UUID.randomUUID().toString();
    db.update("INSERT INTO receipts(id, order_id, cents) VALUES (?, ?, ?)",
            receipt, order.id(), quote.cents());
    return Map.of("receipt", receipt);
});
```

The helper reserves the key, runs the callback and saves its result in one independent transaction. A concurrent duplicate waits for that transaction. A matching request reads the saved result. A changed operation or input with the same ID is rejected. A rollback removes both the reservation and any writes made through the supplied template.

Keep remote calls outside this callback. A PostgreSQL rollback cannot undo an HTTP request. Remote services must implement their own deduplication. Keep receipts for the entire period in which requests can repeat. Chronos does not purge them automatically.

## Upgrading from Chapter 7

Apply the [V2 migration](../chronos-storage-jdbc/src/main/resources/chronos/migration/V2__crash_recovery.sql) before polling. The default JDBC store runs Flyway at startup unless the host sets `chronos.schema.initialize=false`. Existing tasks default to unsafe. Both the stored task and the loaded plan must permit replay. Use a new workflow version when changing the receiver contract.

[Previous · Worker runtime](CHAPTER-07.md) · [Next · Automatic idempotency](CHAPTER-08-5.md) · [Roadmap](ROADMAP.md)
