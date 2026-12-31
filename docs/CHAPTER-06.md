# Chapter 6 · How does Chronos pick the next task?

In the examples, `client` is the application’s `ChronosClient` and `driver` is the [ManualDriver](../chronos-core/src/main/java/dev/chronos/api/ManualDriver.java). Spring supplies both through the same engine bean.

In Chapter 5 you knew the run ID. Imagine restarting the JVM with 200 unfinished runs. The caller has lost its list of IDs. PostgreSQL still knows which steps are ready.

```java
driver.tick(id);   // You choose the run
driver.tickNext(); // PostgreSQL chooses one eligible run
```

Both return an optional snapshot after at most one step. Empty means no Java handler ran. A poll can still advance a timer or record a recovery decision. Work may still be locked, delayed or waiting for another deployment.

## What did we change in the engine?

We added a second way to reserve work. Compare the two methods in [DefaultChronosClient](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java).

~~~java
// tick(id)
return store.reserve(runId).map(this::execute);

// tickNext()
return reserveNext().map(this::execute);
~~~

Only the selection changes. Both calls reach the same Chapter 5 method that invokes Java and saves the outcome.

What is `supported`? Imagine two deployments share a database. One understands receipt workflow v1. The other has just added v2 with a new handler. The first deployment must leave v2 tasks alone. We compute the exact workflow names and versions this process can execute, then filter the queue before taking a lock.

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

Why lock the **run**? Both claiming a task and finishing one can change the same run’s revision. Acquiring its lock first gives those operations a common order. Once we hold it, we check that the task is still READY and due before changing it to LEASED.

## 3 · Why use both a lock and a lease?

| When | What protects the work? |
|---|---|
| Choosing a task | A **row lock** lasts until the claim transaction ends. |
| Running Java | A **lease** stored in PostgreSQL identifies the owner and generation for five minutes. The lock is already gone. |
| Saving the result | The store locks the run again and checks the revision, task identity, owner, generation, attempt and deadline. A mismatch rolls back the transaction. |

Every new claim also increments a number called the **generation**. Suppose A reports busy and becomes eligible again. Attempt two can have the same owner and operation ID as attempt one. Its generation is different. A late report from the first attempt cannot overwrite the new result.

**Check yourself.** A returns after six minutes. Can it schedule B? No. The lease expired. Even if Java succeeded externally, Chronos cannot accept that result. The next poll applies the [Chapter 8 recovery rules](CHAPTER-08.md). Repeating an external operation requires a separate safety decision.

[TaskQueueTest](../chronos-storage-jdbc/src/test/java/dev/chronos/jdbc/TaskQueueTest.java) races eight callers for one task and checks stale results. Run `./db verify` to reproduce it. [Chapter 6.5](CHAPTER-06-5.md) adds annotated steps. [Chapter 7](CHAPTER-07.md) adds the worker loop and lease renewal.
