# Chronos

Chronos is an **embedded workflow engine for Spring Boot**. You split a business process into Java methods. Chronos records each completed step in PostgreSQL, saves its result, and tracks what should run next. It runs inside your application and needs no separate workflow server.

Imagine an order service that calculates a price and then issues a receipt. The application restarts after saving the price. By the time it comes back, the price has changed. **Which price goes on the receipt?** With Chronos, the receipt method receives the original saved quote.

Use Chronos when a process spans several operations and you need to know which ones finished, which can be retried, and what happened to a particular request. For a few database writes that already fit in one transaction, a regular Spring service is simpler.

## Try it locally

You need Java 25, Maven and a running Docker installation with Compose. From the repository root, run

```sh
./db trace annotations
```

This starts local PostgreSQL and runs a Spring Boot integration test. It uses a test pricing service and makes no purchase.

```text
1   quote saved   Quote[cents=750]
    New Spring context, same PostgreSQL database
2   issue busy    RETRY_SCHEDULED
3   issue saved   Receipt[orderId=O-42, totalCents=750]   COMPLETED
```

The test closes the first Spring context. The second reads the saved quote and retries only the receipt step. See the [workflow](chronos-spring-boot-starter/src/test/java/dev/chronos/orders/OrderWorkflow.java) and the [code driving it](chronos-spring-boot-starter/src/test/java/dev/chronos/AnnotatedWorkflowTest.java).

## Use Chronos in a Spring Boot application

### 1. Add the starter

This project is a development snapshot built with Spring Boot 4.1.1. Run `mvn install` in this repository to install the modules in your local Maven repository. Add this dependency to your application's `pom.xml`.

```xml
<dependency>
    <groupId>dev.chronos</groupId>
    <artifactId>chronos-spring-boot-starter</artifactId>
    <version>0.1.0-SNAPSHOT</version>
</dependency>
```

Configure the application's PostgreSQL `DataSource`. In manual mode, before the first client call, run `dev.chronos.jdbc.ChronosSchema.migrate(dataSource)` during startup. This applies the Flyway migrations in the `chronos` schema. The starter registers a `ChronosClient` bean automatically.

### 2. Define the steps

Put this class in a package your application scans. This simplified version uses a fixed price and succeeds on the first attempt. In an application you can inject your existing pricing service through the constructor.

```java
import dev.chronos.boot.annotation.FromStep;
import dev.chronos.boot.annotation.Step;
import dev.chronos.boot.annotation.Workflow;

@Workflow(name = "receipts", version = 1)
public class ReceiptWorkflow {
    public record Order(String id, int quantity) {}
    public record Quote(int cents) {}
    public record Receipt(String orderId, int totalCents) {}

    @Step(order = 1)
    public Quote quote(Order order) {
        return new Quote(order.quantity() * 250);
    }

    @Step(order = 2)
    public Receipt issue(Order order, @FromStep("quote") Quote price) {
        return new Receipt(order.id(), price.cents());
    }
}
```

`@Workflow` makes the class a Spring bean. Each method receives the original order. `@FromStep` tells Chronos to load an earlier result from PostgreSQL. Keep data for each order in the input and results because the bean is shared.

### 3. Enable background execution

Add this to your Spring Boot application's `application.yml` to let Chronos pick up ready tasks automatically.

~~~yaml
chronos:
  worker:
    enabled: true
    concurrency: 2
~~~

The default JDBC store applies migrations before polling. If you already apply them separately, set `chronos.worker.migrate=false` and migrate before starting Spring. The [worker chapter](docs/CHAPTER-07.md) covers connection capacity, lease renewal and graceful shutdown.

### 4. Start a run and read the result

Inject `dev.chronos.api.ChronosClient` as `chronos`. Call the following from a method outside a host transaction.

```java
var order = new ReceiptWorkflow.Order("O-42", 3);
var id = chronos.start(ReceiptWorkflow.class, order.id(), order);

// In a later request, look up the result. It is empty until issue succeeds.
var receipt = chronos.output(id, "issue", ReceiptWorkflow.Receipt.class);
```

The order ID is the business key. Resubmitting the same workflow name, version, key and input returns the same run ID. Conflicting submissions fail. The shorter `start(ReceiptWorkflow.class, order)` creates a fresh run every time.

With the worker enabled, `start` saves the run and the worker executes the steps. Use `inspect(id)` to check status or `history(id, -1, 20)` for the first 20 events.

**Manual mode is the default.** Leave the worker disabled to drive each step with `tick(id)` or take one eligible task with `tickNext()`. Manual calls use the calling thread and do not count toward worker concurrency.

## What happens when something fails?

- A step can throw `RetryableStepException` when another attempt is safe. `@Retry(maxAttempts = 3, delay = "5s")` allows up to three attempts in total. The worker picks up the retry when due. In manual mode a later tick does that job.
- An unexpected runtime exception puts the run in `REVIEW`. An external operation may already have succeeded. Use a stable operation ID with receivers that support deduplication.
- After a crash, the next poll can recover an expired lease. Only explicitly idempotent tasks with attempts left can replay. Other expired tasks enter `REVIEW`. [Chapter 8](docs/CHAPTER-08.md) shows how to make a PostgreSQL write repeatable.

## Protect a step from duplicate writes

```java
@Step(order = 1)
@Retry(maxAttempts = 3)
@Idempotent
public void credit(Credit input) {
    wallets.credit(input.walletId(), input.amount());
}
```

Use Spring JDBC on the same DataSource. Chronos commits the wallet change and receipt together. If the worker crashes before finishing the task, the next eligible attempt returns the stored result.

For remote calls use `@Idempotent(mode = Idempotent.Mode.EXTERNAL)` and forward `context.operationId()` to a provider that deduplicates requests. [Chapter 8.5](docs/CHAPTER-08-5.md) covers both modes and migration from the removed `@Retry` flag.

**Upgrade** · Apply Flyway V2 before using this version. Existing tasks retain the conservative default of no crash replay.

## Explore the project

| Command | What you can check |
|---|---|
| `./db trace idempotency` | Restart Spring after a wallet credit and verify a single ₹500 write. |
| `./db trace recovery` | A child JVM dies after issuing a receipt. Attempt two returns that same receipt. |
| `./db trace worker` | Two slots, a queued third run, lease renewal, shutdown and restart. |
| `./db trace retry` | A failed attempt leaves the workflow on the same step. |
| `./db trace queue` | A second run proceeds while the first is locked. |
| `mvn test` | Java rules and Spring setup without PostgreSQL integration tests. |
| `./db verify` | Full build with PostgreSQL integration tests. |
| `./db stop` | Stop the development database and keep its data. |

[Build Chronos chapter by chapter](docs/CHAPTER-01.md) · [Spring API walkthrough](docs/CHAPTER-06-5.md) · [Code map](docs/CODE-MAP.md) · [Architecture](docs/HLD.md) · [Detailed design](docs/LLD.md) · [Requirements](docs/REQUIREMENTS.md) · [Roadmap](docs/ROADMAP.md)
