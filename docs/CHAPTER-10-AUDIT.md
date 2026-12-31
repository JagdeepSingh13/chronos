# Chapter 10a · Original integration audit

**Historical findings.** This records the baseline before implementation. [Chapter 10](CHAPTER-10.md) describes the fixes and current regression checks.

**Verdict at `741b49c`** · The installed starter works for an isolated pilot. Three reproduced correctness issues block a general release. Keep the five modules and the embedded PostgreSQL design. Fix the contracts between the host and engine first.

## 1 · What a developer actually needs

A Boot application supplies PostgreSQL, adds the starter, enables the worker and puts a `@Workflow` bean under component scanning. Boot discovers the client, migrates the default store and starts polling. A developer can submit a workflow and read typed output without learning task leases or writing a controller for Chronos.

```java
var runId = chronos.start(Checkout.class, order.id(), order);
var status = chronos.inspect(runId);
```

Use the same business key for retries of one submission. The two-argument overload generates a fresh key. In the current snapshot, keep submissions independent of uncommitted business records. Read [the integration limits](../README.md#integration-limits) first.

## 2 · Three release blockers

### A1 · A rolled-back order leaves an active workflow

**Observed.** In a Spring JDBC transaction, insert an order, call `start`, then roll back. The orders table was empty. The workflow was ACTIVE. A worker could act on missing data.

**Why.** [JdbcWorkflowStore](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) shares a REQUIRES_NEW template across submission, signals, cancellation, review and worker writes. The template commits independently of the caller.

**Change.** Separate submission from worker transactions. For supported Spring JDBC hosts, join a transaction on the same DataSource or open one when absent. Inside the host transaction the returned UUID is provisional. Preserve independent short claim, renewal and finish transactions. Specify enlistment for other commands explicitly. A callback after commit still has a crash window. Use an outbox when the stores cannot share a transaction.

**Pass when** a second connection sees neither order nor task before commit, rollback leaves no run, event or task, and commit exposes all of them. Repeat with concurrent duplicate business keys.

### A2 · A lost response can look like a failed payment

**Observed.** A simulated provider deduplicated two calls by operation ID and recorded one charge. Both calls lost their replies and threw `RetryableStepException`. The workflow ended FAILED. No real payment was made.

**Why.** [MethodActivity](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/MethodActivity.java) converts that exception to TRANSIENT. [WorkflowRun.apply](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) treats exhausted transient retries as failure and can compensate earlier work. A provider key prevents double charging but cannot prove that the first charge failed.

**Change.** Distinguish definite refusal from unknown outcome. Permit repeat-safe replay within budget. If the effect remains unknown, enter REVIEW before cleanup. Until then, reserve `RetryableStepException` for known no-effect failures and surface ambiguous replies as unexpected exceptions.

**Pass when** the lost-response case enters REVIEW with no automatic compensation, a confirmed rejection follows the failure policy, and a later confirmed success reuses the original key.

### A3 · Review can approve a missing result

**Observed.** Confirm a String-returning step with an empty output map, then approve the next wait. Chronos accepted the decision. The next step needed the missing value through `@FromStep` and entered REVIEW.

**Why.** [ReviewDecision](../chronos-core/src/main/java/dev/chronos/api/ReviewDecision.java) exposes a storage map. The store checks revision and size but lacks the declared Java result type. [AnnotatedWorkflows](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/AnnotatedWorkflows.java) decodes the value only when another method needs it.

**Change.** Resolve the actual blocked task and its direction. Validate a typed result against the pinned binding before writing the decision. Recheck revision and task identity under the run lock. Keep operator authentication and evidence verification in the host.

**Pass when** missing, malformed, wrong-type and stale decisions leave state and history unchanged. A valid result must survive restart and reach the next method. A void step accepts an empty result.

## 3 · Developer API review

These recommendations describe the original audit. [Chapter 10.5](CHAPTER-10-5.md) supersedes the proposed compatibility delegates.

| Developer task | Keep | Simplify before stabilizing |
|---|---|---|
| Submit and inspect | `start`, `inspect`, `output`, `history` | Lead with keyed starts. Give fresh starts an explicit name. Offer stable errors for missing run, conflict, stale decision and incompatible plan. |
| Declare methods | `@Workflow`, `@Step`, `@FromStep`, `@Compensate` | Keep ordinary Java methods. Explain that direct calls bypass the engine. Keep `@EnableChronos` for explicit imports only. |
| Retry safely | Separate `@Retry` and `@Idempotent` | Describe confirmed refusal and uncertain delivery separately. Keep operation IDs stable and avoid a mandatory context argument for local JDBC writes. |
| Receive a signal | `@Await` and stable delivery IDs | Return a disposition for accepted, duplicate or late delivery. Offer typed payload binding alongside the map API. |
| Operate a run | Revision checks, history and compensation | Give hosts a narrow operator interface for resolution and sensitive evidence. Report the actual blocked corrective step. |
| Drive manually | `tick` and `tickNext` | Move to a dedicated manual execution interface with compatibility delegates. Empty means no method ran. A final timer can still have committed progress. |
| Extend the engine | `Activity`, `StartRequest`, explicit plans and `WorkflowStore` | Document extension contracts separately. Application code should never need a store, registry, codec or concrete client. |

## 4 · Source audit by module

The remaining findings come from code inspection. Each has a verification target in the [roadmap](ROADMAP.md).

| Area | Finding and next check |
|---|---|
| A4 · [Core](../chronos-core/src/main/java/dev/chronos/core/WorkflowRun.java) | Keep pure transitions. During cleanup the cursor points backwards. [Client view](../chronos-engine/src/main/java/dev/chronos/engine/DefaultChronosClient.java) falls back to the forward ID in REVIEW, even when its correction is blocked. Test failed cleanup and expose direction, task ID and original failure separately. |
| A5 · [Engine](../chronos-engine/src/main/java/dev/chronos/engine/TaskWorker.java) | Slots and heartbeats are bounded. The worker depends on a concrete client and logs a generic cycle failure. Narrow that dependency, measure renewal failures and test pool starvation, shutdown and two JVMs competing under database interruption. |
| A6 · [JDBC](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcWorkflowStore.java) | One class owns plan comparison, polling, task fencing, transitions, reads and commands. Extract query mapping and claim SQL behind the existing store. Keep one transaction owner. Measure the full JSON plan comparison per poll before optimizing. Preserve V1–V3 upgrade tests. |
| A7 · [Signal inbox](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/WaitInbox.java) | A signal received during REVIEW is classified LATE even if a confirmed result later advances to that wait. Reusing that delivery ID cannot rebuffer it. Define a recoverable disposition and test review → approval → resume. |
| A8 · [Spring Boot](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/ChronosAutoConfiguration.java) | Migration depends on worker enablement. A missing or ambiguous DataSource can suppress store and client creation. A custom client can suppress the worker. Test manual mode, two DataSources, overrides and missing schema. Require a clear startup diagnostic when enabled polling cannot run. |
| A9 · [Method binding](../chronos-spring-boot-autoconfigure/src/main/java/dev/chronos/boot/workflow/MethodActivity.java) | The plan pins type names and protection mode. It cannot detect changed DTO fields or method bodies. The adapter builds a private mapper. Test old payloads on upgrades, custom serialization and proxy invocation before changing codecs. |
| A10 · [Starter](../chronos-spring-boot-starter/pom.xml) | The installed JAR includes Boot discovery through auto-configuration. The auto-configuration JAR lacks configuration metadata. Generate metadata for worker properties and verify packaged defaults. Keep a separate consumer build to catch accidental reactor dependencies. |
| A11 · [Receipts](../chronos-storage-jdbc/src/main/java/dev/chronos/jdbc/JdbcIdempotency.java) | Local deduplication needs one participating Spring JDBC transaction. Independent nested commits and other data sources escape it. Test these boundaries and define retention for receipts, payloads, history and signal IDs before offering purge. |
| A12 · Operations | `history` returns review evidence to its callers. Keep the host responsible for access control. Test redaction, sensitive evidence access and bounded metric labels before introducing management endpoints. |

## 5 · Original audit evidence

The original consumer reported A1–A3 as observations. The [current test](../integration-tests/starter-consumer/src/test/java/shop/StarterConsumerTest.java) asserts the corrected behavior. The table below records the original run.

| Check | Audit result |
|---|---|
| Installed snapshot, Boot 4.1.1, JDK 25 | Discovery, migration, background execution, durable wait, restart, signal and typed output passed |
| Existing suite with PostgreSQL 17 | 62 passed, one opt-in trace skipped. Used an isolated source copy with only the test database port changed. |
| Plain Maven install | 24 passed, 39 skipped. Database coverage requires the integration flag. |
| Java 21 target | JDK 25 compiled the reactor with `-Djava.version=21` and ran non-database tests. A real Java 21 runtime remains unverified. |
| Outside this audit | Publication, real remote providers, multi-JVM failover, production load, JPA and other Boot versions |

[Previous · Long-running workflows](CHAPTER-09.md) · [Architecture](HLD.md) · [Implementation contracts](LLD.md) · [Next work](ROADMAP.md)
