# Chapter 6.5 · Write a workflow with Spring annotations

By Chapter 6 we could execute a workflow, but the developer still had to build a definition, register activity beans and convert results into maps. A developer who already has a pricing service should be able to call it from a regular Java method.

We added a Spring layer that reads annotations and creates those same definitions and activities for the developer. The execution engine and queue still follow the previous chapters.

Run `./db trace annotations`. We’ll follow one order through the code behind that command.

## 1 · Write the steps

Open [OrderWorkflow](../chronos-spring-boot-starter/src/test/java/dev/chronos/orders/OrderWorkflow.java). Spring injects a pricing service through the constructor. Here are the two methods from that class.

~~~java
@Step(order = 1)
@Transactional(readOnly = true)
public Quote quote(Order order) {
    return new Quote(pricing.total(order.quantity()));
}

@Step(order = 2)
@Retry(maxAttempts = 2, delay = "0s")
public Receipt issue(Order order, @FromStep("quote") Quote quote, ActivityContext context) {
    if (context.attempt() == 1) throw new RetryableStepException("Service busy");
    return new Receipt(order.id(), quote.cents());
}
~~~

We deliberately make the first receipt attempt fail in the test. In a real service, only report a retryable failure when you know repeating the operation is safe. The receipt method never calls the pricing service. Its second argument is the quote that Chronos saved.

| Annotation | What it tells Chronos |
|---|---|
| `@Workflow(name = "order-receipts", version = 1)` | Spring manages this class. The name and version identify its plan in PostgreSQL. |
| `@Step(order = 1)` | Run this method first. Its method name is the step ID unless you set `id`. |
| `@FromStep("quote") Quote quote` | Read the stored return value of quote. Calling quote again could produce a different price. |
| `@Retry(maxAttempts = 2, delay = "0s")` | Allow one more attempt if the method throws `RetryableStepException`. Both attempts count. |

Use the same concrete input type as the first parameter of every step. Return a non-null JSON-compatible value or `void`. Extra parameters can request earlier outputs or an optional `ActivityContext` for the attempt and stable operation ID. Prefer small Java records. Keep per-run state out of fields because Spring shares the bean.

## 2 · Start a run

Inject `ChronosClient` as `chronos` and `ManualDriver` as `driver`. These calls follow the [integration test](../chronos-spring-boot-starter/src/test/java/dev/chronos/AnnotatedWorkflowTest.java).

```java
var order = new Order("O-42", 3);
var id = chronos.start(OrderWorkflow.class, order.id(), order);
driver.tick(id);  // quote saves 750 cents
driver.tick(id);  // issue reports busy, retry scheduled
driver.tick(id);  // issue succeeds
var receipt = chronos.output(id, "issue", Receipt.class).orElseThrow();
```

Use a stable business key when requests may repeat. The same key and input return the same run ID. The explicit `startFresh(OrderWorkflow.class, order)` starts a fresh run every time. Starting saves work. In manual mode a caller drives execution with `tick(id)` or `tickNext()`. [Chapter 7](CHAPTER-07.md) automates this loop.

## 3 · How does an annotation become executable code?

An annotation is a label Java can read at runtime. Look at [Workflow.java](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/annotation/Workflow.java). `@Component` lets Spring discover the class and construct the bean. `@Retention(RUNTIME)` keeps the annotation available so Chronos can read its name and version.

We use reflection, Java’s ability to inspect a class and its methods while the application runs. Chronos reads the annotations once at startup and prepares an activity for each step.

```text
Startup   @Workflow → WorkflowDefinition
          @Step     → StepSpec.Call + MethodActivity
          @Retry    → RetryPolicy

One tick  reserve → load Order and previous outputs → call Spring bean → save outcome
```

[AnnotatedWorkflows.register](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/AnnotatedWorkflows.java) reads method metadata at startup. It sorts steps by order and checks their signatures. Duplicate orders, forward references and mismatched result types fail early.

[MethodActivity.execute](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/MethodActivity.java) reconstructs arguments and calls the Spring bean. The bean's own `@Transactional` can open a transaction for the step. Chronos has already committed its claim. The step's transaction and the Chronos result commit are separate.

## 4 · What happened in the terminal?

| Moment | What we saw | Why it matters |
|---|---|---|
| Tick 1 | `Quote[cents=750]` | The test pricing bean calculated 3 × 250. Chronos stored the result as JSON. |
| Spring context closes | The original workflow bean disappears. | The next context must read PostgreSQL to continue. |
| Tick 2 | `RETRY_SCHEDULED` | The receipt service reported busy. The quote stayed complete. |
| Tick 3 | `Receipt[orderId=O-42, totalCents=750]` | Chronos reconstructed the Quote, passed it to issue and saved the receipt. |

We verified this by closing and reopening the Spring context in the same JVM. The completed quote survived. Recovering a crash while a handler is still running is a separate problem for Chapter 8.

## 5 · Use it in a host application

- Run `mvn install` from the Chronos root and add `dev.chronos:chronos-spring-boot-starter:0.1.0-SNAPSHOT` to the host. For this manual example, configure its PostgreSQL DataSource. The starter prepares the schema at startup.
- Place the workflow under the application's component scan. Import annotations from `dev.chronos.boot` and the client and retry exception from `dev.chronos.api`. The starter discovers the configuration. `@EnableChronos` also supports explicit import.
- Use public synchronous instance methods. Top-level generic types, primitive method signatures and asynchronous steps are unsupported. The encoded map is limited to 64 KiB. Give renamed methods stable IDs and bump the workflow version when the plan or payload changes incompatibly.
- Throw `RetryableStepException` only when repeating the work is safe. Other runtime exceptions lead to REVIEW. Reuse `context.operationId()` when the receiver accepts an idempotency key.

[Code map](CODE-MAP.md) · [Roadmap](ROADMAP.md)
