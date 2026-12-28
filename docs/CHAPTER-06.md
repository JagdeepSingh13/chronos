# Chapter 6 · How does Chronos pick the next task?

In Chapter 5 you knew the run ID. Imagine restarting the JVM with 200 unfinished runs. The caller has lost its list of IDs. PostgreSQL still knows which steps are ready.

```java
client.tick(id);   // You choose the run
client.tickNext(); // PostgreSQL chooses one eligible run
```

Both return an optional snapshot after at most one step. Empty means this call found nothing it could claim. Work may still be locked, delayed or waiting for another deployment.

## 1 · Watch two runs

Run `./db trace queue`. Each run needs A then B. [EngineTest.queue](../chronos-spring-boot-starter/src/test/java/dev/chronos/EngineTest.java) starts Run 1 first and holds its row lock on a separate database connection for one tick. Predict which step goes first.

| Call | Step executed | Why |
|---|---|---|
| 1 | Run 2 · A | Run 1 is locked. Run 2 can proceed. |
| 2 | Run 1 · A | The lock is released. This is the oldest due task. |
| 3 | Run 2 · B | Run 2 finished A first, so its B was scheduled first. |
| 4 | Run 1 · B | Only one ready task remains. |
| 5 | Empty | Both runs finished. |

The test holds a real lock to make the order repeatable. The application makes each call explicitly.

## 2 · Read the three methods that matter

1. [DefaultChronosClient.tickNext](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) asks the store for work. Spring supplies the plans and activities. The client computes which name and version pairs have all required handlers once at startup.
2. [JdbcWorkflowStore.lockNext](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) joins tasks to runs. A task tells us **when** to run. Its run tells us **which version and step** are current. Look at the last two lines of SQL.
3. In the same file, `reserveLocked` rechecks the task, records the lease and saves a claim event. Both tick methods now follow the same path through `execute` and `finish`.

```sql
ORDER BY t.available_at, t.id
LIMIT 1 FOR UPDATE OF r SKIP LOCKED
```

The first line prefers the earliest due task and breaks ties by task ID. The second locks one run row. A competing caller skips a busy run, so the queue can process a later task first.

## 3 · Why use both a lock and a lease?

| When | What protects the work? |
|---|---|
| Choosing a task | A **row lock** lasts until the claim transaction ends. |
| Running Java | A **lease** stored in PostgreSQL identifies the owner and generation for five minutes. The lock is already gone. |
| Saving the result | The store locks the run again and checks the revision, task identity, owner, generation, attempt and deadline. A mismatch rolls back the transaction. |

**Check yourself.** A returns after six minutes. Can it schedule B? No. The lease expired. Even if Java succeeded externally, Chronos cannot accept that result. The task stays leased until recovery is implemented. Repeating an external operation requires a separate safety decision.

[TaskQueueTest](../chronos-storage-jdbc/src/test/java/dev/chronos/jdbc/TaskQueueTest.java) races eight callers for one task and checks stale results. Run `./db verify` to reproduce it. [Chapter 7](ROADMAP.md) will add the worker loop and lease renewal.
