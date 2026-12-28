# Chronos · Build roadmap

[HLD](HLD.md) · [LLD](LLD.md) · [Decisions](DECISIONS.md) · [Interactive trace](trace.html)

**Current chapter 1 · Design documented. Next chapter 2 · Maven layout.** The previous M0/M1 work is a working prototype. Keep its domain rules, startup discovery and regression checks. The old M2 plan is superseded. Chapters below are a build order for the target design.

Use the same learning loop each time. Predict a change in R17, locate the component that owns it, implement the permanent contract, inspect the result and update the diagrams. No separate business application is required.

| Chapter | What to learn and build | Exit checkpoint |
|---|---|---|
| 1 · System design | Trace A → B → C through the JVM and PostgreSQL. Agree on boundaries, recovery guarantees, schema and dependency direction. | Explain why a crash before and after the B commit leads to different next tasks. |
| 2 · Project foundation | Convert the root to a Maven aggregator with Java 25 and Boot dependency management. Move existing core and Boot packages with their tests. Set up the five module dependencies from the LLD. | A root build passes existing checks. Core compiles without Boot. The imports resource is packaged in auto-configuration. |
| 3 · Domain and API | Define versioned plans, stable step IDs, run states, typed outcomes, policies, client and activity contracts. Preserve the M1 transition cases. | Trace success, stale outcome, exhausted failure and wait entry. Reject invalid definitions before a run starts. |
| 4 · Storage | Create migrations and Spring JDBC implementations for the five tables. Define the transaction boundary and lock order. Use real PostgreSQL in focused integration checks. | A failed write rolls back state and history together. Concurrent starts converge on one matching business key. |
| 5 · Execution engine | Build the coordinator, pure decisions, start and inspect paths, handler resolution, output handoff and finalization. Invoke one step under caller control. | One accepted completion writes the result, current state, event and next work together. Repeating it creates no extra task. |
| 6 · Task queue | Implement due selection, short claims, ownership, generation and lease predicates. | Competing claimers cannot acquire the same valid lease. A stale completion writes nothing. |
| 7 · Worker runtime | Connect the claim loop, executor, bounded concurrency, renewals, backpressure and graceful stop. | One process drains eligible work without holding a database connection through handler calls. |
| 8 · Recovery | Add bounded retries, backoff, safe reclaim, receiver deduplication contract and review for uncertain effects. | Repeat the B crash experiment. Verify independent effects and attempts separately. Restart during backoff. |
| 9 · Long-running workflows | 9a · Persist waits and signals. 9b · Coordinate cancellation and compensation. 9c · Verify version compatibility and audited review resolution. | One winner per wait. Corrective work survives restart. An old execution never silently changes versions. |
| 10 · Boot distribution | Complete the starter, host DataSource integration, typed settings, bean overrides and lifecycle hooks. | A minimal Spring context discovers Chronos through the packaged dependency, runs work, shuts down and resumes against the same database. |
| 11 · Multiple replicas | Exercise two JVMs against one database. Verify claim fairness, expiry, rolling upgrades, capacity limits and database interruption. | Stop one replica during B. Surviving workers recover eligible work. A delayed stale result cannot advance the run. |
| 12 · Evidence and release | Publish queue and run metrics, contention profiles, reproducible failure scripts, API guide, versioning policy and measured benchmarks. | A new checkout reproduces an end-to-end run and a crash. Account for every submitted run and compare receiver receipts with task history. |

## Release boundaries

- **After Chapter 5** · One persisted step under explicit control. No unattended worker yet.
- **After Chapter 8** · A single-process sequential engine with recovery for repeat-safe tasks.
- **After Chapter 10** · An installable embedded Boot starter.
- **After Chapter 12** · A documented portfolio release with measured limits.

## Direct the next chapter

Before moving files, inspect the dependency diagram in [LLD](LLD.md). Keep Java package names stable and move each source with its test. Decide whether a proposed class belongs to rules, orchestration, SQL or Boot wiring. A domain class needing a database import is a reason to revisit its boundary.

Deferred until a concrete need appears are arbitrary Java replay, parallel graphs, a remote server, Kafka transport and a standalone dashboard.
