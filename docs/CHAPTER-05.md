# Chapter 5 · Execute one real step

**Goal** · Replace manual success reports with a call to a Java handler. Run `./db trace` to [follow the execution](CODE-MAP.md), or `./db verify` for the full suite. Open EngineTest in chronos-spring-boot-starter to follow the working code.

## 1 · Let Spring assemble the engine

A bean is an object Spring creates or receives and manages. Find Host in EngineTest. Its three @Bean methods supply the plan and the two Activity objects. The plan names steps A and B. Their handlers are named read and write.

Open ChronosAutoConfiguration. @AutoConfiguration lets Boot discover the library. @ConditionalOnSingleCandidate(DataSource.class) guards the JDBC store. @ConditionalOnBean waits for a store definition before registering the client. @ConditionalOnMissingBean respects host overrides. ObjectProvider collects all Activity beans into the client constructor.

The client is a Spring bean even though its Java class has no @Service annotation. Registering it explicitly lets the host use it without scanning library packages. The host runs ChronosSchema.migrate before first use.

## 2 · Start and advance

```java
var id = client.start(request("hello"));
client.tick(id); // A reads hello, returns HELLO
client.tick(id); // B sees HELLO in context.outputs().get("A")
client.tick(id); // Optional.empty(), no work remains
```

Here request is the helper in EngineTest. Open DefaultChronosClient.start. It validates every required handler before creating the run. In tick, one call reserves at most one due step and invokes its handler on the caller’s thread. An empty result means no work is ready. Use inspect to distinguish waiting, busy and finished runs.

## 3 · Follow the transaction boundaries

| Where to pause in the debugger | What to inspect |
|---|---|
| JdbcWorkflowStore.reserve | The ready row becomes leased. The context contains input, operation ID, attempt and earlier outputs. |
| DefaultChronosClient.invoke | The claim has committed. No transaction is active. The handler runs here. |
| JdbcWorkflowStore.finish | The store checks revision and ownership, applies the outcome, saves output and schedules the next step in one commit. |

Wrapping tick in @Transactional would hold a host transaction across arbitrary handler code. Call tick outside a host transaction. The store uses Spring TransactionTemplate for two short transactions. Never retry an external effect merely because a result commit failed.

## 4 · Predict the failure path

A declared transient failure with remaining budget makes the same task eligible after its configured delay. A later tick retries it with the same operation ID. A permanent failure stops the run. A thrown runtime exception or invalid result sends it to REVIEW because the external effect may have happened.

**Current limits** · Reservations last five minutes. There is no renewal or automatic reclaim yet. A crash, late finish or failed result commit can leave a task leased. Use short handlers during this chapter. Signals, cancellation and background polling remain on the roadmap. Oversized results go to REVIEW.

[Next · Choose work from the queue](CHAPTER-06.md) · [Roadmap](ROADMAP.md) · [Low-level design](LLD.md)
