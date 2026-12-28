# Chapter 3 · From a plan to a run

Open chronos-core/src/main/java/dev/chronos. The core package defines the rules. The api package defines how a host calls Chronos and how Chronos calls host code.

## 1 · Pin the definition

Read WorkflowKey and WorkflowRegistry. Imagine D v1 is A → B. D v2 is A → X → B. At index 1, v1 expects B and v2 expects X. A name alone would be ambiguous. The registry indexes each plan by its name and version together.

## 2 · Describe a step

Read StepSpec. A Call identifies a step and the handler that performs it. Two different steps can reuse one handler. A Wait describes a signal and a deadline. It needs no worker while suspended. WorkflowRegistry.resolve checks handler names before execution. Boot currently registers plans. The engine will call resolve when starting work.

## 3 · Read the public API in both directions

- Host → ChronosClient. A StartRequest selects a version, supplies input and includes a stable business key for duplicate submissions. The interface defines start, inspect, history, signal and cancel. A concrete client comes later.
- Chronos → Activity. The host provides name() and execute(context). ActivityContext carries the run, step, earlier outputs, stable operation ID and current attempt. Return a StepOutcome using the step ID, even when the handler has a different name.

One run can have many tasks. One task can have several attempts. The task keeps its operation ID across retries. A run revision counts accepted changes, including retries. It is independent of the workflow version.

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

This exercise supplies outcomes by hand. The task owner will supply attempt numbers. Retry delays and wait deadlines are metadata until the scheduler exists. No database or background process runs here.
