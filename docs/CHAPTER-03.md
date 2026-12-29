# Chapter 3 · How does Chronos know what comes next?

Two orders follow the same steps. O-42 already has a quote. O-43 just arrived. If we stored the current step on a shared Spring bean, advancing O-42 could also move O-43 forward.

We separated the **instructions** from the **progress of each run**.

## 1 · Write the instructions once

~~~java
var plan = new WorkflowDefinition("receipts", List.of("quote", "issue"));
var first = new WorkflowRun("O-42", plan, 0);
var second = new WorkflowRun("O-43", plan, 0);

var updated = first.apply(new StepOutcome.Success("quote"));
~~~

This is the Java model in isolation. The short constructor creates a version 1 definition. We use readable IDs here. The database assigns UUIDs to real runs.

| Object | Next index | Next step |
|---|---|---|
| `first` | 0 | quote |
| `updated` | 1 | issue |
| `second` | 0 | quote |

[WorkflowRun.apply](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) returns a new snapshot. That lets us calculate the next state before deciding whether it is safe to save. Reporting success for issue while quote is due raises an error.

## 2 · Why do we need a version?

Suppose tomorrow we insert an approval step between quote and issue. Index 1 now means approval. Existing orders must continue to use their original plan. [WorkflowRegistry](../chronos-core/src/main/java/dev/chronos/core/WorkflowRegistry.java) looks up the exact name and version stored on the run.

Each [StepSpec](../chronos-core/src/main/java/dev/chronos/core/StepSpec.java) describes either a Java call or a wait. A call names the handler and its retry policy. A wait records what signal to expect and how long to wait. [Chapter 9](CHAPTER-09.md) explains how signals and timers resume a wait.

## 3 · Who reports success or failure?

We defined two directions for the API. The application calls [ChronosClient](../chronos-core/src/main/java/dev/chronos/api/ChronosClient.java) to start a run and inspect progress. Chronos calls an [Activity](../chronos-core/src/main/java/dev/chronos/api/Activity.java) to perform work. Chapter 6.5 shows how a Spring method becomes an activity.

The activity receives the original input, earlier results, attempt number and operation ID. It reports a [StepOutcome](../chronos-core/src/main/java/dev/chronos/core/StepOutcome.java). A successful step advances the index. A retry changes the revision while keeping the same index and operation ID. That is how Chronos records another attempt without claiming another step succeeded.

## 4 · Watch a retry

From the project root run `mvn -pl chronos-core test`, then `jshell --class-path chronos-core/target/classes`. Paste the block below. Predict which counter changes when A reports busy.

```java
import dev.chronos.core.*;
import dev.chronos.api.*;
import java.util.*;
import java.time.Duration;
var key = new WorkflowKey("D", 2);
var call = new StepSpec.Call("A", "check", new RetryPolicy(2, Duration.ofSeconds(5)));
var pause = new StepSpec.Wait("X", "approved", Duration.ofHours(1));
var plan = new WorkflowDefinition(key, List.of(call, pause));
var request = new StartRequest(key, "job-17", Map.of());
var registry = new WorkflowRegistry(List.of(plan));
var run = new WorkflowRun("R17", registry.find(request.workflow()).orElseThrow(), 0);
var busy = new StepOutcome.Failure("A", "busy", StepOutcome.Kind.TRANSIENT);
var retry = run.apply(busy, 1);
var waiting = retry.apply(new StepOutcome.Success("A"), 2);
for (var r : List.of(run, retry, waiting)) {
    System.out.println(r.status() + "  index=" + r.nextIndex() + "  revision=" + r.revision());
}
/exit
```

| Snapshot | Index | Revision | Why |
|---|---|---|---|
| ACTIVE | 0 | 0 | A is ready |
| ACTIVE | 0 | 1 | A can retry. No successful step yet. |
| WAITING | 1 | 2 | A succeeded. X needs a signal. |

Try replacing the second success with `retry.apply(busy, 2)`. The second failure exhausts the two-attempt budget. An uncertain external result goes to REVIEW immediately.

This exercise supplies outcomes by hand. Each apply increments the revision once. The [full engine](CODE-MAP.md) also records a claim before each result. A manual tick or the [worker](CHAPTER-07.md) triggers each due retry. No database or background process runs here.

[Next · Save progress in PostgreSQL](CHAPTER-04.md)
