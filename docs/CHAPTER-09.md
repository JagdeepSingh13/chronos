# Chapter 9 · Long-running workflows

An order reserves the last item in stock. A manager has two days to approve shipment. The application may restart several times before anyone responds.

**What keeps the order alive?** One PostgreSQL row records the wait. The worker returns to the queue immediately. No sleeping Java thread, open transaction or in-memory timer is needed.

```text
reserve → WAITING for approval → approved before deadline → ship → COMPLETED
                  ├─ timeout → release reservation → FAILED
                  └─ cancel  → release reservation → CANCELLED
```

## 9a · Pause and resume

Start with these methods inside a Spring `@Workflow`. The host supplies the inventory and shipping services.

```java
@Step(order = 1)
public String reserve(Order order) {
    return inventory.hold(order.id());
}

@Step(order = 2)
@Await(id = "approval", signal = "approved", timeout = "2d")
public void ship(Order order, ActivityContext ctx) {
    String approver = ctx.outputs().get("approval").get("by");
    shipping.dispatch(order.id(), approver);
}
```

[`@Await`](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/annotation/Await.java) inserts a wait **before** the annotated method. When reserve succeeds, Chronos saves its output and opens the wait in the same commit.

The application's authenticated approval endpoint submits a signal, a message addressed to one run.

```java
chronos.deliver(runId, "approved", "event-71", Map.of("by", "Alice"));
```

- `approved` selects the wait. `approval` is its step ID, used to read the payload.
- `event-71` identifies this delivery. Reuse it on every retry. Changing the key or payload under that ID fails.
- [WaitInbox](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/WaitInbox.java) saves early deliveries. A matching delivery accepted before the database deadline wins. At or after the deadline, timeout wins. Both paths lock the same run and close the wait once.
- Signal delivery schedules the next task. The worker invokes Java later. In manual mode, call `tick(runId)` or `tickNext()`. A poll can close a final timer and return empty because there was no Java method to invoke.

**Timer only.** Use `@Await(id = "delay", timeout = "30m")` before a reminder. With no signal the deadline resumes execution. A signal wait fails on timeout by default. Set `continueOnTimeout = true` for an optional signal and handle the missing payload. Keep approval mandatory for shipping.

## 9b · Cancel and clean up

```java
chronos.cancel(runId, "cancel-42");
```

Reuse the request ID if the response is lost. Cancellation stops new forward work. Closing a wait is easy. Releasing inventory requires application code.

```java
@Compensate("reserve")
public void release(Order order, @FromStep("reserve") String hold) {
    inventory.release(hold);
}
```

**Compensation** means performing a new corrective action. Chronos keeps the original reservation and its result in history. [WorkflowRun](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) walks successful steps backwards, skipping those without a correction. If A and B succeeded, cleanup runs undo-B then undo-A. Each has its own task ID, lease and retry policy. Apply [Chapter 8.5](CHAPTER-08-5.md) to each repeat-safe action, including corrections.

| What is happening when cancellation arrives? | What Chronos does |
|---|---|
| Open wait or untouched task | Close it and start any required cleanup |
| Method running | Enter CANCELLING. A confirmed success joins cleanup. An unknown result enters REVIEW. |
| Attempted task awaiting retry | Enter REVIEW because a prior effect may exist |
| Cleanup underway | Continue the recorded cleanup plan. A failed or uncertain correction enters REVIEW after eligible retries. |

When cleanup finishes, the stored target determines whether the run ends in CANCELLED or FAILED. A correction cannot undo an irreversible action unless the application provides an appropriate remedy.

## 9c · Recover safely after deployment

**Version compatibility.** [Migration V3](../chronos-storage-jdbc/src/main/resources/chronos/migration/V3__long_running.sql) adds a plan snapshot to new runs. Workers match name, version and plan structure before claiming work. A different deployment skips incompatible runs so an older compatible worker can still serve them. Direct access with an incompatible definition fails. Restore the original version to resume. Older rows have only name and version. Changes to method bodies or DTO internals still require developer judgment and a new version when incompatible.

**Operator review.** Verify the effect with the receiver first. Inject `WorkflowOperator` as `operator` only in an authorized host service. Here the provider confirmed the call had no effect.

```java
var run = chronos.inspect(runId).orElseThrow();
operator.resolve(runId, new ReviewDecision(run.revision(), operatorId,
        "Provider case 247, no charge", ReviewDecision.Result.CONFIRMED_NO_EFFECT, Map.of()));
```

A confirmed absence ends forward work and cleans up earlier successes. For `CONFIRMED_SUCCESS`, supply the original output, using an empty map for void or the stored `json` envelope for typed results. A blocked correction requires confirmed completion. The host authenticates the operator and verifies the evidence. [Chapter 10](CHAPTER-10.md) adds typed confirmSuccess and rejects incompatible results. Chronos rejects stale revisions and saves operator, evidence and decision in `history(...).detail()`. Keep secrets out of evidence.

## Run it

Run `./db trace approval`. [LongWorkflowTest](../chronos-spring-boot-starter/src/test/java/dev/chronos/LongWorkflowTest.java) closes Spring during a wait, reopens it, submits the same approval twice and verifies one shipment step. A second order cancels and releases its original hold. [LongRunningTest](../chronos-storage-jdbc/src/test/java/dev/chronos/jdbc/LongRunningTest.java) exercises deadline races, cleanup recovery and review against PostgreSQL.

[Previous · Automatic idempotency](CHAPTER-08-5.md) · [Next · Integration audit](CHAPTER-10.md) · [Roadmap](ROADMAP.md)
