# Chronos · Design decisions

[HLD](HLD.md) · [LLD](LLD.md) · [Roadmap](ROADMAP.md)

## Existing prototype

M0 established immutable step definitions, a per-run cursor and one read-only registry per Spring context. M1 added typed outcomes and an immutable transition on WorkflowRun. Invalid outcomes raise an exception. A matching failure currently stops the run. These rules are verified in the existing code.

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

## Choices to review before implementation

- Chapter 3 uses immutable string maps at the API boundary. Choose the persisted schema version and payload limits with the Chapter 4 codec.
- Chapter 4 · The host explicitly migrates the chronos schema. Compare version and stored JSONB directly for duplicate starts. Keep deduplication records until a retention policy is agreed.
- Chapter 7 · Pick lease duration, heartbeat interval, concurrency and shutdown grace period from handler behavior and pool capacity.
- Chapter 9 · Specify operator permissions and evidence required to resolve uncertain external effects.

When revising a decision, record the failure that motivates it, options considered, the new invariant, and which chapter will demonstrate it.
