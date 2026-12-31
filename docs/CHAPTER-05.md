# Chapter 5 · Execute one real step

In the examples, `client` is the application’s `ChronosClient` and `driver` is the [ManualDriver](../chronos-core/src/main/java/dev/chronos/api/ManualDriver.java). Spring supplies both through the same engine bean.

In Chapter 4 we told the store that A succeeded. In a real application someone needs to call A, collect its return value and decide what to save. We built [DefaultChronosClient](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) to do that job.

Start with the two methods that drive a run. This simplified excerpt omits the shutdown checks that the worker uses before calling a method and before saving its result.

~~~java
public Optional<RunView> tick(UUID runId) {
    return store.reserve(runId).map(this::execute);
}

private RunView execute(WorkflowStore.Invocation task) {
    var outcome = invoke(handlers.get(task.handler()), task.context());
    var updated = store.finish(task, outcome);
    return view(updated);
}
~~~

Read the first method as “if we got a task, execute it.” If there is nothing ready, Java skips the call to execute and returns an empty Optional. One tick runs at most one method, even when the next step becomes ready immediately.

## 1 · Let Spring assemble the engine

A bean is an object Spring manages. Find `Host` in [EngineTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/EngineTest.java). Its three @Bean methods supply the plan and the two Activity objects. The plan names steps A and B. Their handlers are named read and write.

How does a string like `read` turn into a method call? [ChronosAutoConfiguration](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/ChronosAutoConfiguration.java) collects the activity beans. The client builds a map keyed by each activity’s name. When the database returns a task for A, the plan identifies `read` as its handler and the map gives us the object to call.

Boot creates the JDBC store when it can select a DataSource. It creates the client when a store is available. The conditional bean declarations let a host supply its own implementation.

The client is a Spring bean even though its Java class has no @Service annotation. Registering it explicitly lets the host use it without scanning library packages. The default store prepares the schema before the client becomes available.

## 2 · Start and advance

```java
var id = client.start(request("hello"));
driver.tick(id); // A reads hello, returns HELLO
driver.tick(id); // B sees HELLO in context.outputs().get("A")
driver.tick(id); // Optional.empty(), no work remains
```

Run `./db trace` to watch this sequence. Here `request` is the helper in EngineTest. Open DefaultChronosClient.start. It validates every required handler before creating the run. In tick, one call reserves at most one due step and invokes its handler on the caller’s thread. An empty result means no work is ready. Use inspect to distinguish waiting, busy and finished runs.

Why does B see HELLO? A returned it in a success outcome. The store saved that output under step ID A. On the second tick the store rebuilt the activity context from PostgreSQL. B reads the same value even if the original Java object no longer exists.

## 3 · Why are there two database transactions?

A handler could spend seconds waiting for a remote service. Keeping a row locked and a database connection occupied for that whole call would waste resources. We commit the claim, run Java, then open a second transaction to save the result.

| Where to pause in the debugger | What to inspect |
|---|---|
| JdbcWorkflowStore.reserve | The ready row becomes leased. The context contains input, operation ID, attempt and earlier outputs. |
| DefaultChronosClient.invoke | The claim has committed. The handler may open its own Spring transaction. |
| JdbcWorkflowStore.finish | The store checks revision and ownership, applies the outcome, saves output and schedules the next step in one commit. |

Wrapping tick in @Transactional would hold a host transaction across arbitrary handler code. Call tick outside a host transaction. The store uses Spring TransactionTemplate for two short transactions. Never retry an external effect merely because a result commit failed.

## 4 · Predict the failure path

| Run this | What the handler reports | What Chronos saves |
|---|---|---|
| `./db trace retry` | Busy on the first attempt | A becomes ready again after its delay. The operation ID stays the same. |
| `./db trace reject` | Permanent failure | FAILED. B never starts. |
| `./db trace throw` | An unexpected exception | REVIEW. The handler might already have changed an external system. |

**Manual mode** · Reservations default to five minutes. Only the [background worker](CHAPTER-07.md) renews leases. A crash, late finish or failed result commit can leave a task leased. Use short handlers during this chapter. See [Chapter 8](CHAPTER-08.md) for expired lease recovery. Oversized results go to REVIEW.

[Next · Choose work from the queue](CHAPTER-06.md) · [Roadmap](ROADMAP.md) · [Low-level design](LLD.md)
