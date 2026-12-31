# Chronos · Design decisions

[HLD](HLD.md) · [LLD](LLD.md) · [Roadmap](ROADMAP.md)

## Existing prototype

M0 established immutable step definitions, a per-run cursor and one read-only registry per Spring context. M1 added typed outcomes and an immutable transition on WorkflowRun. Invalid outcomes raise an exception. Chapter 3 extended this rule to distinguish retryable and uncertain results. These rules are verified in the existing code.

## Chapter 1 · Proposed v1 baseline

| Choice | Why | Cost or condition to revisit |
|---|---|---|
| Embedded Spring Boot library | The host already provides a JVM, configuration and a database. | Workers stop with it. Independent scaling may justify a remote service later. |
| Explicit sequential steps | Progress has an inspectable boundary. The cursor counts successful forward steps. | A long handler must be split to gain finer recovery. Parallel graphs need a different position model. |
| Current snapshot plus ordered audit history | Recovery reads the current rows. Developers can inspect accepted changes. | Every business transition must keep both consistent. History alone need not reconstruct a run. |
| PostgreSQL for state and pending work | One transaction can commit completion and enqueue the next step. | Polling and lock contention consume database capacity. Measure before adding a broker. |
| Separate logical task and attempt identities | Stable task ID helps receivers deduplicate. Changing claim generation rejects stale writes. | External systems need repeat safety or an explicit reconciliation path. |
| Explicit version on every start | A deployment cannot silently change the meaning of an index. | Keep old plan and handler versions available until old runs finish. |
| Five Maven modules | Keeps rules, runtime, SQL and framework plumbing independently usable. | More build configuration. Preserve existing packages to limit churn. |
| One trusted application per namespace | Keeps authorization and database ownership with the host. | Multi-tenant isolation would require new keys and access controls. |
| One business key per workflow name across versions | Retries cannot silently create a second run after deployment. | Pin the requested version. Use a fresh key for intentionally new work. |

## Chapter 2 · Implemented

The root aggregates five modules and manages their versions. Each child declares its own dependencies. Auto-configuration directly uses core types, so it declares core explicitly. The starter supplies the runtime PostgreSQL driver. See the [build walkthrough](CHAPTER-02.md).

## Storage decisions and future choices

- Chapter 3 uses immutable string maps at the API boundary. Chapter 4 stores input and output as JSONB, with a 64 KiB limit per encoded map.
- Chapter 4 · The starter prepares the chronos schema unless the host takes responsibility. Compare version and stored JSONB directly for duplicate starts. Keep deduplication records until a retention policy is agreed.
- Chapter 7 · [Worker settings](CHAPTER-07.md) are configurable per application.
- Chapter 9 · Specify operator permissions and evidence required to resolve uncertain external effects.

When revising a decision, record the failure that motivates it, options considered, the new invariant, and which chapter will demonstrate it.

## Chapter 5 · Spring-managed execution

Register the client and store through conditional @Bean methods. Spring assembles the dependencies while the engine remains independent of component scanning. Use explicit transaction boundaries around reservation and completion. One tick runs at most one due task. Automatic claim recovery remains future work.

## Chapter 5 review · One execution path

- The client exposes only working operations. Removed the unsupported signal and cancel declarations and their placeholder types. Those designs remain in Chapter 9.
- WorkflowStore.completeReady was a prototype shortcut. Storage callers use reserve followed by finish so all paths check ownership and record the same history. Chapter 4 now exercises this path. No migration or history rewrite is required.
- WorkflowRegistry.validate takes the client's existing set of handler names instead of indexing the activity list again. This replaces resolve. The client validates once per start.
- Oversized output after a handler runs is unsafe to repeat. Save a REVIEW decision instead of abandoning the claim.
- Remaining risks include expired claims after a crash, unbounded total size of accumulated earlier outputs and no automatic wait resumption. Measure payload growth before scaling. The database stores supplied failure reasons, so handlers must avoid putting secrets in them.

## Chapter 6 · Task selection

Use the existing ready-task index and lock one run with SKIP LOCKED. A busy run can be overtaken. Both caller-driven tick methods use the same reservation and completion checks. Queue selection accepts only exact plan versions with all handlers available in this application. Leave expired leases alone until recovery policy is defined.

## Chapter 6.5 · Spring annotations

- Compile annotations into existing definitions and activities at startup. Manual definitions can coexist with annotated ones. Invoke the managed bean to retain Spring advice.
- Keep Jackson and Spring out of core. The adapter uses a dedicated JSON mapper and verifies that the declared type can read the value before saving it. Existing string maps and the schema stay unchanged.
- The class-based start accepts an explicit business key for deduplication. The two-argument convenience form uses a fresh UUID. The output API reads a saved successful step and returns empty for absent or void results.
- Only an explicit RetryableStepException reports a transient failure. Unknown runtime failures still go to REVIEW. The adapter stores a generic reason to keep exception details out of history.
- Integration change for custom implementations · ChronosClient gains typed start and output methods, WorkflowStore gains output lookup and DefaultChronosClient receives a WorkflowCodec. The starter supplies these dependencies automatically.

## Chapter 7 · One polling loop per execution slot

Keep the worker opt-in. Two slots by default give independent runs a chance to progress while keeping pending tasks in PostgreSQL. Separate heartbeat threads keep renewals independent of handler latency. Shutdown wakes idle loops and allows active slots to finish before requesting interruption. The default JDBC store migrates at startup unless the host manages its own migrations. Chapter 8 handles expired tasks.

## Chapter 8 · Recovery after a lost response

Use the existing polling path to recover expired leases. Require explicit replay permission in both the original task and the current definition. Exhausted unknown outcomes enter REVIEW. Persist one retry deadline so polling and restarts cannot change the selected delay. A receiver may use JdbcIdempotency for effects in its own PostgreSQL transaction. The stable operation ID travels across attempts while the generation fences stale completions.

## Chapter 8.5 · Automatic idempotency

Separate the attempt budget in `@Retry` from the effect contract in [@Idempotent](CHAPTER-08-5.md). Reuse the V2 receipt and stable task UUID. Only same-transaction JDBC effects can commit atomically with the receipt. External calls require receiver deduplication because a response can be lost before the local receipt commits.

## Chapter 9 · Long-running workflows

The run row serializes signals, deadlines, completion and cancellation. Buffered delivery leaves the lease revision intact. A cancellation during a live claim adds one revision and permits only that fenced claim to report its result. Reverse tasks reuse the same queue and keep their own operation IDs. A missing definition on one replica cannot prove the version is permanently unavailable, so the poller leaves it for compatible workers. Hosts authorize review decisions and supply evidence.

## Chapter 10 · Integration contracts

The [original audit](CHAPTER-10-AUDIT.md) reproduced three failures through the installed dependency. [Chapter 10](CHAPTER-10.md) keeps the five modules and verifies the following changes.

- Join a compatible host transaction for start. A callback after commit could lose submissions on a crash. Other commands retain their independent commits pending Chapter 11.
- Track unknown effects durably. Safe replay and certainty of delivery are separate facts. A later refusal cannot disprove a previous charge.
- Match a blocked operation and validate the Java result before changing state. The host still authorizes the operator and verifies evidence.
- Expose ChronosClient, ManualDriver and WorkflowOperator on the same bean. Separate schema ownership from worker startup. [Chapter 10.5](CHAPTER-10-5.md) lists the pre-release API changes.
